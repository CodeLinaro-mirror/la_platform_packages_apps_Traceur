/*
 * Copyright (C) 2015 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License
 */

package com.android.traceur;

import android.system.Os;
import android.util.Log;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import perfetto.protos.DataSourceDescriptorOuterClass.DataSourceDescriptor;
import perfetto.protos.FtraceDescriptorOuterClass.FtraceDescriptor.AtraceCategory;
import perfetto.protos.TraceConfigOuterClass.TraceConfig;
import perfetto.protos.TracingServiceStateOuterClass.TracingServiceState;
import perfetto.protos.TracingServiceStateOuterClass.TracingServiceState.DataSource;

/**
 * Utility functions for calling Perfetto
 */
public class PerfettoUtils {

    static final String TAG = "Traceur";
    public static final String NAME = "PERFETTO";

    private static final String OUTPUT_EXTENSION = "perfetto-trace";
    private static final String TEMP_DIR = "/data/local/traces/";
    private static final String TEMP_TRACE_LOCATION = "/data/local/traces/.trace-in-progress.trace";

    private static final String PERFETTO_TAG = "traceur";
    private static final String MARKER = "PERFETTO_ARGUMENTS";
    private static final int LIST_TIMEOUT_MS = 10000;
    private static final int STARTUP_TIMEOUT_MS = 10000;
    private static final int STOP_TIMEOUT_MS = 30000;
    private static final long MEGABYTES_TO_BYTES = 1024L * 1024L;
    private static final long SECONDS_TO_MILLISECONDS = 1000L;
    private static final long MINUTES_TO_MILLISECONDS = 60L * 1000L;

    // This is 2x larger than the default buffer size to account for multiple processes being
    // specified.
    private static final int HEAP_DUMP_PER_CPU_BUFFER_SIZE_KB = 32 * 1024;
    private static final int HEAP_DUMP_MAX_LONG_TRACE_SIZE_MB = 10 * 1024;
    private static final int HEAP_DUMP_MAX_LONG_TRACE_DURATION_MINUTES = 10;

    // The total amount of memory allocated to the two target buffers will be divided according to a
    // ratio of (BUFFER_SIZE_RATIO - 1) to 1.
    private static final int BUFFER_SIZE_RATIO = 8;

    private static final int SYSTEM_INFO_BUFFER_SIZE_KB = 1024;

    // Dedicated buffer for the (large, opt-in) android.display.video data source. Appended
    // only when that option is enabled, so the default trace configuration is unchanged.
    private static final int DISPLAY_VIDEO_BUFFER_SIZE_KB = 32 * 1024;
    private static final String DISPLAY_VIDEO_BUFFER_NAME = "display_video";
    public static final String DISPLAY_VIDEO_DATA_SOURCE_NAME = "android.display.video";

    // atrace trace categories that will result in added data sources in the Perfetto config.
    private static final String CAMERA_TAG = "camera";
    private static final String GFX_TAG = "gfx";
    private static final String MEMORY_TAG = "memory";
    private static final String NETWORK_TAG = "network";
    private static final String POWER_TAG = "power";
    private static final String SCHED_TAG = "sched";
    private static final String WEBVIEW_TAG = "webview";
    private static final String WINDOW_MANAGER_TAG = "wm";

    // Custom trace categories.
    private static final String SYS_STATS_TAG = "sys_stats";
    private static final String LOG_TAG = "logs";
    private static final String CPU_TAG = "cpu";
    private static final String WATTSON_TAG = "wattson";
    private static final String MESSAGEQUEUE_TAG = "mq";

    // Statsd atoms. Values should be aligned with frameworks/proto_logging/stats/atoms.proto.
    private static final int DESKTOP_MODE_UI_CHANGED = 818;
    private static final int DESKTOP_MODE_SESSION_TASK_UPDATE = 819;
    private static final int DESKTOP_MODE_TASK_SIZE_UPDATED = 935;

    public String getName() {
        return NAME;
    }

    public String getOutputExtension() {
        return OUTPUT_EXTENSION;
    }

    // Traceur will not verify that the input TraceConfig will start properly before attempting to
    // record a trace.
    public boolean traceStart(TraceConfig config) {
        if (isTracingOn()) {
            Log.e(TAG, "Attempting to start perfetto trace but trace is already in progress");
            return false;
        } else {
            recoverExistingRecording();
        }

        return startPerfettoWithProtoConfig(config);
    }

    public boolean traceStart(Collection<String> tags, int bufferSizeKb, boolean winscope,
            boolean displayVideo, boolean inputEvents, boolean apps, boolean longTrace,
            boolean attachToBugreport, int maxLongTraceSizeMb, int maxLongTraceDurationMinutes) {
        if (isTracingOn()) {
            Log.e(TAG, "Attempting to start perfetto trace but trace is already in progress");
            return false;
        } else {
            recoverExistingRecording();
        }

        StringBuilder config = new StringBuilder();
        appendBaseConfigOptions(config, attachToBugreport, longTrace, maxLongTraceSizeMb,
                maxLongTraceDurationMinutes);

        // The user chooses a per-CPU buffer size due to atrace limitations.
        // So we use this to ensure that we reserve the correctly-sized buffer.
        int numCpus = Runtime.getRuntime().availableProcessors();

        // Allots 1 / BUFFER_SIZE_RATIO to the small buffer and the remainder to the large buffer,
        // (less the size of the buffer reserved for unchanging system information).
        int totalBufferSizeKb = numCpus * bufferSizeKb - SYSTEM_INFO_BUFFER_SIZE_KB;
        int targetBuffer1Kb = totalBufferSizeKb / BUFFER_SIZE_RATIO;
        int targetBuffer0Kb = totalBufferSizeKb - targetBuffer1Kb;

        // This is target_buffer: 0, which is used for ftrace and the ftrace-derived
        // android.gpu.memory.
        appendTraceBuffer(config, targetBuffer0Kb);

        // This is target_buffer: 1, which is used for additional data sources.
        appendTraceBuffer(config, targetBuffer1Kb);

        // This is target_buffer: 2, used for unchanging system information like the packages
        // list.
        appendTraceBuffer(config, SYSTEM_INFO_BUFFER_SIZE_KB);

        // Named buffer for display video (`display_video`). Appended only when the
        // opt-in is enabled, so the default configuration (video off) is byte-for-byte unchanged.
        if (displayVideo && perfettoDataSourceExists(DISPLAY_VIDEO_DATA_SOURCE_NAME)) {
            appendTraceBuffer(config, DISPLAY_VIDEO_BUFFER_SIZE_KB, DISPLAY_VIDEO_BUFFER_NAME);
        }

        appendFtraceConfig(config, tags, apps);

        appendSystemPropertyConfig(config, tags);
        appendPackagesListConfig(config);
        appendAflagsConfig(config);
        appendStatsdConfig(config, tags);
        appendProcStatsConfig(config, tags, /* targetBuffer = */ 1);
        appendAdditionalDataSources(config, tags, winscope, displayVideo, inputEvents, longTrace,
                /* targetBuffer = */ 1);

        return startPerfettoWithTextConfig(config.toString());
    }

    private void appendPackagesListConfig(StringBuilder config) {
            config.append("data_sources: {\n")
                .append("  config { \n")
                .append("    name: \"android.packages_list\"\n")
                .append("    target_buffer: 2\n")
                .append("  }\n")
                .append("}\n");
    }

    private void appendAflagsConfig(StringBuilder config) {
        config.append("data_sources: {\n")
            .append("  config { \n")
            .append("    name: \"android.aflags\"\n")
            .append("    target_buffer: 2\n")
            .append("  }\n")
            .append("}\n");
    }

    private void appendSystemPropertyConfig(StringBuilder config, Collection<String> tags) {
        if (tags.contains(WINDOW_MANAGER_TAG)) {
            config.append("data_sources: {\n")
                    .append("  config { \n")
                    .append("    name: \"android.system_property\"\n")
                    .append("    target_buffer: 0\n")
                    .append("    android_system_property_config {\n")
                    .append("      property_name: \"debug.tracing.desktop_mode_visible_tasks\"\n")
                    .append("    }\n")
                    .append("  }\n")
                    .append("}\n");
        }
    }

    private void appendStatsdConfig(StringBuilder config, Collection<String> tags) {
        List<Integer> rawPushAtomIds = new ArrayList<>();
        if (tags.contains(WINDOW_MANAGER_TAG)) {
            rawPushAtomIds.add(DESKTOP_MODE_UI_CHANGED);
            rawPushAtomIds.add(DESKTOP_MODE_SESSION_TASK_UPDATE);
            rawPushAtomIds.add(DESKTOP_MODE_TASK_SIZE_UPDATED);
        }

        if (rawPushAtomIds.size() > 0) {
            config.append("data_sources: {\n")
                    .append("  config { \n")
                    .append("    name: \"android.statsd\"\n")
                    .append("    target_buffer: 1\n")
                    .append("    statsd_tracing_config {\n");

            for (int id : rawPushAtomIds) {
                config.append("      raw_push_atom_id: " + id + "\n");
            }

            config.append("    }\n")
                    .append("  }\n")
                    .append("}\n");
        }
    }


    public boolean stackSampleStart(boolean attachToBugreport) {
        if (isTracingOn()) {
            Log.e(TAG, "Attemping to start stack sampling but perfetto is already active");
            return false;
        } else {
            recoverExistingRecording();
        }

        StringBuilder config = new StringBuilder();
        appendBaseConfigOptions(config, attachToBugreport, /* longTrace = */ false,
                /* maxLongTraceSizeMb */ 0, /* maxLongTraceDurationMinutes = */ 0);

        // Number of cores * 16MiB. 16MiB was chosen as it is the default for Traceur traces.
        int targetBufferKb = Runtime.getRuntime().availableProcessors() * (16 * 1024);
        appendTraceBuffer(config, targetBufferKb);

        appendLinuxPerfConfig(config, /* targetBuffer = */ 0);
        appendProcStatsConfig(config, /* tags = */ null, /* targetBuffer = */ 0);

        return startPerfettoWithTextConfig(config.toString());
    }

    public boolean heapDumpStart(Collection<String> processes, boolean continuousDump,
            int dumpIntervalSeconds, boolean attachToBugreport) {
        if (isTracingOn()) {
            Log.e(TAG, "Attempting to start heap dump but perfetto is already active");
            return false;
        } else {
            recoverExistingRecording();
        }

        if (processes.isEmpty()) {
            Log.e(TAG, "Attempting to start heap dump but list of processes is empty.");
            return false;
        }

        StringBuilder config = new StringBuilder();

        // A long trace is used to avoid data loss.
        appendBaseConfigOptions(config, attachToBugreport, /* longTrace = */ true,
                HEAP_DUMP_MAX_LONG_TRACE_SIZE_MB, HEAP_DUMP_MAX_LONG_TRACE_DURATION_MINUTES);

        int targetBufferKb =
                Runtime.getRuntime().availableProcessors() * HEAP_DUMP_PER_CPU_BUFFER_SIZE_KB;
        appendTraceBuffer(config, targetBufferKb);

        appendAndroidJavaHprofConfig(config, processes, continuousDump, dumpIntervalSeconds,
                /* targetBuffer = */ 0);
        appendProcStatsConfig(config, /* tags = */ null, /* targetBuffer = */ 0);

        return startPerfettoWithTextConfig(config.toString());
    }

    public void traceStop() {
        Log.v(TAG, "Stopping perfetto trace.");

        if (!isTracingOn()) {
            Log.w(TAG, "No trace appears to be in progress. Stopping perfetto trace may not work.");
        }

        String cmd = "perfetto --stop --attach=" + PERFETTO_TAG;
        try {
            Process process = TraceUtils.execWithTimeout(cmd, null, STOP_TIMEOUT_MS);
            if (process != null && process.exitValue() != 0) {
                Log.e(TAG, "perfetto traceStop failed with: " + process.exitValue());
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public boolean traceDump(File outFile) {
        traceStop();

        // Short-circuit if a trace was not stopped.
        if (isTracingOn()) {
            Log.e(TAG, "Trace was not stopped successfully, aborting trace dump.");
            return false;
        }

        // Short-circuit if the file we're trying to dump to doesn't exist.
        if (!Files.exists(Paths.get(TEMP_TRACE_LOCATION))) {
            Log.e(TAG, "In-progress trace file doesn't exist, aborting trace dump.");
            return false;
        }

        Log.v(TAG, "Saving perfetto trace to " + outFile);

        try {
            Os.rename(TEMP_TRACE_LOCATION, outFile.getCanonicalPath());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        outFile.setReadable(true, false); // (readable, ownerOnly)
        outFile.setWritable(true, false); // (writable, ownerOnly)
        return true;
    }

    public boolean isTracingOn() {
        String cmd = "perfetto --is_detached=" + PERFETTO_TAG;

        try {
            Process process = TraceUtils.exec(cmd);

            // 0 represents a detached process exists with this name
            // 2 represents no detached process with this name
            // 1 (or other error code) represents an error
            int result = process.waitFor();
            if (result == 0) {
                return true;
            } else if (result == 2) {
                return false;
            } else {
                throw new RuntimeException("Perfetto error: " + result);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // Queries traced for its current service state. Shared by perfettoListCategories()
    // and perfettoDataSourceExists().
    private static TracingServiceState queryTracingServiceState() {
        String cmd = "perfetto --query-raw";

        Log.v(TAG, "Querying service state: " + cmd);
        try {
            // execWithTimeout() cannot be used because stdout must be consumed before the process
            // is terminated.
            Process perfetto = TraceUtils.exec(cmd, null, false);
            TracingServiceState serviceState =
                    TracingServiceState.parseFrom(perfetto.getInputStream());

            // Destroy the perfetto process if it times out.
            if (!perfetto.waitFor(LIST_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.e(TAG, "queryTracingServiceState timed out after " + LIST_TIMEOUT_MS + " ms.");
                perfetto.destroyForcibly();
                return null;
            }

            // The perfetto process completed and failed, but does not need to be destroyed.
            if (perfetto.exitValue() != 0) {
                Log.e(TAG, "queryTracingServiceState failed with: " + perfetto.exitValue());
            }

            return serviceState;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static TreeMap<String,String> perfettoListCategories() {
        TreeMap<String, String> result = new TreeMap<>();

        TracingServiceState serviceState = queryTracingServiceState();
        if (serviceState == null) {
            return result;
        }

        List<AtraceCategory> categories = null;
        for (DataSource dataSource : serviceState.getDataSourcesList()) {
            DataSourceDescriptor dataSrcDescriptor = dataSource.getDsDescriptor();
            if (dataSrcDescriptor.getName().equals("linux.ftrace")) {
                categories = dataSrcDescriptor.getFtraceDescriptor().getAtraceCategoriesList();
                break;
            }
        }

        if (categories != null) {
            for (AtraceCategory category : categories) {
                result.put(category.getName(), category.getDescription());
            }
        }
        return result;
    }

    public static boolean perfettoDataSourceExists(String name) {
        TracingServiceState serviceState = queryTracingServiceState();
        if (serviceState == null) {
            return false;
        }
        for (DataSource dataSource : serviceState.getDataSourcesList()) {
            if (dataSource.getDsDescriptor().getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    // Starts Perfetto with the provided config string.
    private boolean startPerfettoWithTextConfig(String config) {
        // If the here-doc ends early, within the config string, exit immediately.
        // This should never happen.
        if (config.contains(MARKER)) {
            throw new RuntimeException("The arguments to the Perfetto command are malformed.");
        }

        String cmd = "perfetto --detach=" + PERFETTO_TAG
                + " -o " + TEMP_TRACE_LOCATION
                + " -c - --txt"
                + " <<" + MARKER +"\n" + config + "\n" + MARKER;

        Log.v(TAG, "Starting perfetto trace with text config.");
        try {
            Process process = TraceUtils.execWithTimeout(cmd, TEMP_DIR, STARTUP_TIMEOUT_MS);
            if (process == null) {
                return false;
            } else if (process.exitValue() != 0) {
                Log.e(TAG, "perfetto trace start failed with: " + process.exitValue());
                return false;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        Log.v(TAG, "perfetto traceStart succeeded!");
        return true;
    }

    // Starts Perfetto with the provided TraceConfig proto.
    private boolean startPerfettoWithProtoConfig(TraceConfig config) {
        String cmd = "perfetto --detach=" + PERFETTO_TAG
                + " -o " + TEMP_TRACE_LOCATION
                + " -c - ";
        Log.v(TAG, "Starting perfetto trace with proto config.");
        try {
            Process process = TraceUtils.execWithTimeout(cmd, TEMP_DIR,
                    STARTUP_TIMEOUT_MS, config.toByteArray());
            if (process == null) {
                return false;
            } else if (process.exitValue() != 0) {
                Log.e(TAG, "perfetto trace start failed with: " + process.exitValue());
                return false;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        Log.v(TAG, "perfetto traceStart succeeded!");
        return true;
    }

    // Saves an existing temporary recording under a "recovered" filename.
    private void recoverExistingRecording() {
        File recoveredFile = TraceUtils.getOutputFile(
                TraceUtils.getRecoveredFilename());
        if (!traceDump(recoveredFile)) {
            Log.w(TAG, "Failed to recover in-progress trace.");
        }
    }

    // Appends options that can be used in any of Traceur's Perfetto configs.
    private void appendBaseConfigOptions(StringBuilder config, boolean attachToBugreport,
            boolean longTrace, int maxLongTraceSizeMb, int maxLongTraceDurationMinutes) {
        config.append("write_into_file: true\n");

        // Ensure that we flush ftrace every 30s even if cpus are idle.
        config.append("flush_period_ms: 30000\n");

        // If the user has flagged that in-progress trace sessions should be grabbed during
        // bugreports, and BetterBug is present.
        if (attachToBugreport) {
            config.append("bugreport_score: 500\n");
        }

        // Indicates that Perfetto should notify Traceur if the tracing session's status changes.
        config.append("notify_traceur: true\n");

        // Allow previous trace contents to be referenced instead of duplicating.
        config.append("incremental_state_config {\n")
            .append("  clear_period_ms: 15000\n")
            .append("}\n");

        // Add long/short trace-specific options.
        if (longTrace) {
            if (maxLongTraceSizeMb != 0) {
                config.append("max_file_size_bytes: "
                    + (maxLongTraceSizeMb * MEGABYTES_TO_BYTES) + "\n");
            }
            if (maxLongTraceDurationMinutes != 0) {
                config.append("duration_ms: "
                    + (maxLongTraceDurationMinutes * MINUTES_TO_MILLISECONDS)
                    + "\n");
            }

            // Default value for long traces to write to file.
            config.append("file_write_period_ms: 1000\n");
        } else {
            // For short traces, we don't write to the file.
            // So, always use the maximum value here: 7 days.
            config.append("file_write_period_ms: 604800000\n");
        }

        // Set priority boost to be applied to the traced process
        // (sched policy: default, priority: same as a foreground app)
        config.append("priority_boost {\n")
                .append("  policy: POLICY_SCHED_OTHER\n")
                .append("  priority: 10\n")
        .append("}\n");
    }

    // Specifies an additional buffer of size bufferSizeKb. Data sources can reference specific
    // buffers in the order that they are added by this method, or by name if specified.
    private void appendTraceBuffer(StringBuilder config, int bufferSizeKb) {
        appendTraceBuffer(config, bufferSizeKb, null);
    }

    private void appendTraceBuffer(StringBuilder config, int bufferSizeKb, String name) {
        config.append("buffers {\n")
            .append("  size_kb: " + bufferSizeKb + "\n")
            .append("  fill_policy: RING_BUFFER\n");
        if (name != null) {
            config.append("  name: \"" + name + "\"\n");
        }
        config.append("}\n");
    }

    // Appends ftrace-related data sources to buffer 0 (linux.ftrace, android.gpu.memory).
    private void appendFtraceConfig(StringBuilder config, Collection<String> tags, boolean apps) {
        config.append("data_sources {\n")
            .append("  config {\n")
            .append("    name: \"linux.ftrace\"\n")
            .append("    target_buffer: 0\n")
            .append("    ftrace_config {\n")
            .append("      symbolize_ksyms: true\n");

        for (String tag : tags) {
            // Tags are expected to be only letters, numbers, and underscores.
            String cleanTag = tag.replaceAll("[^a-zA-Z0-9_]", "");
            if (!cleanTag.equals(tag)) {
                Log.w(TAG, "Attempting to use an invalid tag: " + tag);
            }
            config.append("      atrace_categories: \"" + cleanTag + "\"\n");
        }

        if (apps) {
            config.append("      atrace_apps: \"*\"\n");
        }

        // Request a dense encoding of the common sched events (sched_switch, sched_waking).
        if (tags.contains(SCHED_TAG)) {
            config.append("      compact_sched {\n");
            config.append("        enabled: true\n");
            config.append("      }\n");
        }

        // These parameters affect only the kernel trace buffer size and how
        // frequently it gets moved into the userspace buffer defined above.
        config.append("      buffer_size_kb: 16384\n")
            .append("    }\n")
            .append("  }\n")
            .append("}\n")
            .append("\n");

        // Captures initial counter values, updates are captured in ftrace.
        if (tags.contains(MEMORY_TAG) || tags.contains(GFX_TAG)) {
             config.append("data_sources: {\n")
                .append("  config { \n")
                .append("    name: \"android.gpu.memory\"\n")
                .append("    target_buffer: 0\n")
                .append("  }\n")
                .append("}\n");
        }
    }

    // Appends the linux.process_stats data source to the specified target buffer.
    private void appendProcStatsConfig(StringBuilder config, Collection<String> tags,
            int targetBuffer) {
        boolean tagsContainsMemory = (tags != null) ? tags.contains(MEMORY_TAG) : false;
        // For process association. If the memory tag is enabled, poll periodically instead of just
        // once at the beginning.
        config.append("data_sources {\n")
            .append("  config {\n")
            .append("    name: \"linux.process_stats\"\n")
            .append("    target_buffer: " + targetBuffer + "\n")
            .append("    process_stats_config {\n");
        if (tagsContainsMemory) {
            config.append("      proc_stats_poll_ms: 60000\n");
        } else {
            config.append("      scan_all_processes_on_start: true\n");
        }
        config.append("    }\n")
            .append("  }\n")
            .append("}\n");
    }

    // Appends the callstack-sampling data source. Sampling frequency is measured in Hz.
    private void appendLinuxPerfConfig(StringBuilder config, int targetBuffer) {
        config.append("data_sources: {\n")
            .append("  config {\n")
            .append("    name: \"linux.perf\"\n")
            .append("    target_buffer: " + targetBuffer + "\n")
            .append("    perf_event_config {\n")
            .append("      all_cpus: true\n")
            .append("      sampling_frequency: 100\n")
            .append("      callstack_sampling {\n")
            .append("        scope {\n")
            // These are known-bad processes that will crash when sampled.
            .append("          exclude_pid: 0\n")
            .append("          exclude_cmdline: \"msm_irqbalance\"\n")
            .append("          exclude_cmdline: \"snapuserd\"\n")
            .append("          exclude_cmdline: \"apexd\"\n")
            .append("          exclude_cmdline: \"/vendor/bin/adsprpcd\"\n")
            .append("          exclude_cmdline: \"/vendor/bin/cdsprpcd\"\n")
            .append("        }\n")
            .append("        kernel_frames: true\n")
            .append("      }\n")
            .append("    }\n")
            .append("  }\n")
            .append("}\n");
    }

    // Appends the heap dump data source.
    private void appendAndroidJavaHprofConfig(StringBuilder config, Collection<String> processes,
            boolean continuousDump, int dumpIntervalSeconds, int targetBuffer) {
        config.append("data_sources: {\n")
            .append("  config: {\n")
            .append("    name: \"android.java_hprof\"\n")
            .append("    target_buffer: " + targetBuffer + "\n")
            .append("    java_hprof_config: {\n");
        for (String process : processes) {
            config.append("      process_cmdline: \"" + process + "\"\n");
        }
        config.append("      dump_smaps: true\n");
        if (continuousDump) {
            config.append("      continuous_dump_config: {\n")
                .append("        dump_phase_ms: 0\n")
                .append("        dump_interval_ms: "
                        + (dumpIntervalSeconds * SECONDS_TO_MILLISECONDS) + "\n")
                .append("      }\n");
        }
        config.append("    }\n")
            .append("  }\n")
            .append("}\n");
    }

    // Appends additional data sources to the specified extra buffer based on enabled trace tags.
    private void appendAdditionalDataSources(StringBuilder config, Collection<String> tags,
            boolean winscope, boolean displayVideo, boolean inputEvents, boolean longTrace,
            int targetBuffer) {
        if (displayVideo && perfettoDataSourceExists(DISPLAY_VIDEO_DATA_SOURCE_NAME)) {
            config.append("data_sources: {\n")
                .append("  config {\n")
                .append("    name: \"" + DISPLAY_VIDEO_DATA_SOURCE_NAME + "\"\n")
                .append("    target_buffer_name: \"" + DISPLAY_VIDEO_BUFFER_NAME + "\"\n")
                .append("  }\n")
                .append("}\n");
        }
        if (tags.contains(POWER_TAG)) {
            config.append("data_sources: {\n")
                .append("  config { \n")
                .append("    name: \"android.power\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("    android_power_config {\n");
            if (longTrace) {
                config.append("      battery_poll_ms: 5000\n");
            } else {
                config.append("      battery_poll_ms: 1000\n");
            }
            config.append("      collect_power_rails: true\n")
                .append("      battery_counters: BATTERY_COUNTER_CAPACITY_PERCENT\n")
                .append("      battery_counters: BATTERY_COUNTER_CHARGE\n")
                .append("      battery_counters: BATTERY_COUNTER_CURRENT\n")
                .append("    }\n")
                .append("  }\n")
                .append("}\n");
        }

        if (tags.contains(SYS_STATS_TAG)) {
            config.append("data_sources: {\n")
                .append("  config { \n")
                .append("    name: \"linux.sys_stats\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("    sys_stats_config {\n")
                .append("      meminfo_period_ms: 1000\n")
                .append("      psi_period_ms: 1000\n")
                .append("      vmstat_period_ms: 1000\n")
                .append("      buddyinfo_period_ms: 1000\n")
                .append("    }\n")
                .append("  }\n")
                .append("}\n");
        }

        if (tags.contains(LOG_TAG)) {
            config.append("data_sources: {\n")
                .append("  config {\n")
                .append("    name: \"android.log\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("  }\n")
                .append("}\n");
        }

        if (tags.contains(CPU_TAG)) {
            appendLinuxPerfConfig(config, /* targetBuffer = */ 1);
        }

        if (tags.contains(GFX_TAG)) {
            config.append("data_sources: {\n")
                .append("  config { \n")
                .append("    name: \"android.surfaceflinger.frametimeline\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("  }\n")
                .append("}\n");
        }

        if (tags.contains(CAMERA_TAG)) {
            config.append("data_sources: {\n")
                .append("  config { \n")
                .append("    name: \"android.hardware.camera\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("  }\n")
                .append("}\n");
        }

        if (tags.contains(NETWORK_TAG)) {
            config.append("data_sources: {\n")
                .append("  config { \n")
                .append("    name: \"android.network_packets\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("    network_packet_trace_config {\n")
                .append("      poll_ms: 250\n")
                .append("    }\n")
                .append("  }\n")
                .append("}\n");
       }

        // Also enable Chrome events when the WebView tag is enabled.
        if (tags.contains(WEBVIEW_TAG)) {
            String chromeTraceConfig =  "{" +
                "\\\"record_mode\\\":\\\"record-continuously\\\"," +
                "\\\"included_categories\\\":[\\\"*\\\"]" +
                "}";
            config.append("data_sources: {\n")
                .append("  config {\n")
                .append("    name: \"track_event\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("    chrome_config {\n")
                .append("      trace_config: \"" + chromeTraceConfig + "\"\n")
                .append("    }\n")
                .append("    track_event_config {\n")
                .append("      enabled_categories: \"*\"\n")
                .append("      enabled_categories: \"__metadata\"\n")
                .append("      timestamp_unit_multiplier: 1000\n")
                .append("      filter_debug_annotations: false\n")
                .append("      enable_thread_time_sampling: true\n")
                .append("      filter_dynamic_event_names: false\n")
                .append("    }\n")
                .append("  }\n")
                .append("}\n")
                .append("data_sources: {\n")
                .append("  config {\n")
                .append("    name: \"org.chromium.trace_metadata\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("    chrome_config {\n")
                .append("      trace_config: \"" + chromeTraceConfig + "\"\n")
                .append("    }\n")
                .append("  }\n")
                .append("}\n");
        }

        if (winscope) {
            config.append("data_sources: {\n")
                .append("  config {\n")
                .append("    name: \"android.inputmethod\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("  }\n")
                .append("}\n");

            config.append("data_sources: {\n")
                .append("  config {\n")
                .append("    name: \"android.surfaceflinger.layers\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("    surfaceflinger_layers_config: {\n")
                .append("      mode: MODE_ACTIVE\n")
                .append("      trace_flags: TRACE_FLAG_INPUT\n")
                .append("      trace_flags: TRACE_FLAG_COMPOSITION\n")
                .append("      trace_flags: TRACE_FLAG_VIRTUAL_DISPLAYS\n")
                .append("    }\n")
                .append("  }\n")
                .append("}\n");

            config.append("data_sources: {\n")
                .append("  config {\n")
                .append("    name: \"android.surfaceflinger.transactions\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("    surfaceflinger_transactions_config: {\n")
                .append("      mode: MODE_ACTIVE\n")
                .append("    }\n")
                .append("  }\n")
                .append("}\n");

            config.append("data_sources: {\n")
                .append("  config {\n")
                .append("    name: \"com.android.wm.shell.transition\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("  }\n")
                .append("}\n");

            config.append("data_sources: {\n")
                .append("  config {\n")
                .append("    name: \"android.protolog\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("    protolog_config: {\n")
                .append("      tracing_mode: ENABLE_ALL\n")
                .append("    }\n")
                .append("  }\n")
                .append("}\n");

            config.append("data_sources: {\n")
                .append("  config {\n")
                .append("    name: \"android.viewcapture\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("  }\n")
                .append("}\n");

            config.append("data_sources: {\n")
                .append("  config {\n")
                .append("    name: \"android.windowmanager\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("  }\n")
                .append("}\n");

            if (inputEvents) {
                // Because the user has explicitly enabled input tracing, record all input events
                // except those going to secure windows.
                config.append("data_sources {\n")
                    .append("  config {\n")
                    .append("    name: \"android.input.inputevent\"\n")
                    .append("    target_buffer: 1\n")
                    .append("    android_input_event_config {\n")
                    .append("      mode: TRACE_MODE_USE_RULES\n")
                    .append("      rules {\n")
                    .append("        trace_level: TRACE_LEVEL_NONE\n")
                    .append("        match_secure: true\n")
                    .append("      }\n")
                    .append("      rules {\n")
                    .append("        trace_level: TRACE_LEVEL_COMPLETE\n")
                    .append("      }\n")
                    .append("      trace_evdev_events: true\n")
                    .append("      trace_dispatcher_input_events: true\n")
                    .append("      trace_dispatcher_window_dispatch: true\n")
                    .append("    }\n")
                    .append("  }\n")
                    .append("}\n");
            } else {
                config.append("data_sources {\n")
                    .append("  config {\n")
                    .append("    name: \"android.input.inputevent\"\n")
                    .append("    target_buffer: 1\n")
                    .append("    android_input_event_config {\n")
                    .append("      mode: TRACE_MODE_USE_RULES\n")
                    .append("      rules {\n")
                    .append("        trace_level: TRACE_LEVEL_NONE\n")
                    .append("        match_secure: true\n")
                    .append("      }\n")
                    .append("      rules {\n")
                    .append("        trace_level: TRACE_LEVEL_COMPLETE\n")
                    .append("        match_all_packages: \"com.android.shell\"\n")
                    .append("        match_all_packages: \"com.android.systemui\"\n")
                    .append("        match_all_packages: \"com.android.launcher3\"\n")
                    .append("        match_all_packages: \"com.android.settings\"\n")
                    .append("        match_ime_connection_active: false\n")
                    .append("      }\n")
                    .append("      rules {\n")
                    .append("        trace_level: TRACE_LEVEL_REDACTED\n")
                    .append("      }\n")
                    .append("      trace_dispatcher_input_events: true\n")
                    .append("      trace_dispatcher_window_dispatch: true\n")
                    .append("    }\n")
                    .append("  }\n")
                    .append("}\n");
            }
        }

        // Enable Wattson minimum configs when Wattson tag is enabled.
        if (tags.contains(WATTSON_TAG)) {
            config.append("data_sources: {\n")
                .append("  config {\n")
                .append("    name: \"linux.sys_stats\"\n")
                .append("    sys_stats_config {\n")
                .append("      cpufreq_period_ms: 100000000\n")
                .append("      cpuidle_period_ms: 100000000\n")
                .append("    }\n")
                .append("  }\n")
                .append("}\n");

            config.append("data_sources: {\n")
                .append("  config {\n")
                .append("    name: \"linux.ftrace\"\n")
                .append("    ftrace_config {\n")
                .append("      ftrace_events: \"cpuhp/cpuhp_enter\"\n")
                .append("      ftrace_events: \"cpuhp/cpuhp_exit\"\n")
                .append("      ftrace_events: \"cpuhp/cpuhp_multi_enter\"\n")
                .append("      ftrace_events: \"devfreq/devfreq_frequency\"\n")
                .append("      ftrace_events: \"ftrace/print\"\n")
                .append("      ftrace_events: \"power/cpu_frequency\"\n")
                .append("      ftrace_events: \"power/cpu_idle\"\n")
                .append("      ftrace_events: \"power/suspend_resume\"\n")
                .append("      ftrace_events: \"sched/sched_switch\"\n")
                .append("    }\n")
                .append("  }\n")
                .append("}\n");
        }

        if (tags.contains(MESSAGEQUEUE_TAG)) {
            config.append("data_sources: {\n")
                .append("  config {\n")
                .append("    name: \"track_event\"\n")
                .append("    target_buffer: " + targetBuffer + "\n")
                .append("    track_event_config {\n")
                .append("      enabled_categories: \"mq\"\n")
                .append("    }\n")
                .append("  }\n")
                .append("}\n");
        }
    }
}
