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

import com.android.traceur.flags.Flags;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import perfetto.protos.AndroidInputEventConfigOuterClass.AndroidInputEventConfig;
import perfetto.protos.AndroidInputEventConfigOuterClass.AndroidInputEventConfig.TraceMode;
import perfetto.protos.AndroidInputEventConfigOuterClass.AndroidInputEventConfig.TraceRule;
import perfetto.protos.AndroidInputEventConfigOuterClass.AndroidInputEventConfig.TraceLevel;
import perfetto.protos.AndroidPowerConfigOuterClass.AndroidPowerConfig;
import perfetto.protos.AndroidPowerConfigOuterClass.AndroidPowerConfig.BatteryCounters;
import perfetto.protos.AndroidSystemPropertyConfigOuterClass.AndroidSystemPropertyConfig;
import perfetto.protos.ChromeConfigOuterClass.ChromeConfig;
import perfetto.protos.StatsdTracingConfigOuterClass.StatsdTracingConfig;
import perfetto.protos.DataSourceConfigOuterClass.DataSourceConfig;
import perfetto.protos.DataSourceDescriptorOuterClass.DataSourceDescriptor;
import perfetto.protos.FtraceConfigOuterClass.FtraceConfig;
import perfetto.protos.FtraceConfigOuterClass.FtraceConfig.CompactSchedConfig;
import perfetto.protos.FtraceDescriptorOuterClass.FtraceDescriptor.AtraceCategory;
import perfetto.protos.JavaHprofConfigOuterClass.JavaHprofConfig;
import perfetto.protos.NetworkTraceConfig.NetworkPacketTraceConfig;
import perfetto.protos.PerfEventConfigOuterClass.PerfEventConfig;
import perfetto.protos.PriorityBoostConfigOuterClass.PriorityBoostConfig;
import perfetto.protos.PriorityBoostConfigOuterClass.PriorityBoostConfig.BoostPolicy;
import perfetto.protos.ProcessStatsConfigOuterClass.ProcessStatsConfig;
import perfetto.protos.ProtologConfig.ProtoLogConfig;
import perfetto.protos.ProtologConfig.ProtoLogConfig.TracingMode;
import perfetto.protos.SurfaceflingerLayersConfig.SurfaceFlingerLayersConfig;
import perfetto.protos.SurfaceflingerLayersConfig.SurfaceFlingerLayersConfig.TraceFlag;
import perfetto.protos.SurfaceflingerTransactionsConfig.SurfaceFlingerTransactionsConfig;
import perfetto.protos.SysStatsConfigOuterClass.SysStatsConfig;
import perfetto.protos.TraceConfigOuterClass.TraceConfig;
import perfetto.protos.TraceConfigOuterClass.TraceConfig.BufferConfig;
import perfetto.protos.TraceConfigOuterClass.TraceConfig.BufferConfig.FillPolicy;
import perfetto.protos.TraceConfigOuterClass.TraceConfig.IncrementalStateConfig;
import perfetto.protos.TracingServiceStateOuterClass.TracingServiceState;
import perfetto.protos.TrackEventConfigOuterClass.TrackEventConfig;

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

        // The user chooses a per-CPU buffer size due to atrace limitations.
        // So we use this to ensure that we reserve the correctly-sized buffer.
        int numCpus = Runtime.getRuntime().availableProcessors();

        // Allots 1 / BUFFER_SIZE_RATIO to the small buffer and the remainder to the large buffer,
        // (less the size of the buffer reserved for unchanging system information).
        int totalBufferSizeKb = numCpus * bufferSizeKb - SYSTEM_INFO_BUFFER_SIZE_KB;
        int targetBuffer1Kb = totalBufferSizeKb / BUFFER_SIZE_RATIO;
        int targetBuffer0Kb = totalBufferSizeKb - targetBuffer1Kb;

        if (!Flags.useTraceConfigProtos()) {
            StringBuilder config = new StringBuilder();
            appendBaseConfigOptions(config, attachToBugreport, longTrace, maxLongTraceSizeMb,
                    maxLongTraceDurationMinutes);

            // This is target_buffer: 0, which is used for ftrace and the ftrace-derived
            // android.gpu.memory.
            appendTraceBuffer(config, targetBuffer0Kb);

            // This is target_buffer: 1, which is used for additional data sources.
            appendTraceBuffer(config, targetBuffer1Kb);

            // This is target_buffer: 2, used for unchanging system information like the packages
            // list.
            appendTraceBuffer(config, SYSTEM_INFO_BUFFER_SIZE_KB);

            // Named buffer for display video (`display_video`). Appended only when the opt-in
            // is enabled, so the default configuration (video off) is byte-for-byte unchanged.
            if (displayVideo && perfettoDataSourceExists(DISPLAY_VIDEO_DATA_SOURCE_NAME)) {
                appendTraceBuffer(config, DISPLAY_VIDEO_BUFFER_SIZE_KB, DISPLAY_VIDEO_BUFFER_NAME);
            }

            appendFtraceConfig(config, tags, apps);

            appendSystemPropertyConfig(config, tags);
            appendPackagesListConfig(config);
            appendAflagsConfig(config);
            appendStatsdConfig(config, tags);
            appendProcStatsConfig(config, tags, /* buffer = */ 1);
            appendAdditionalDataSources(config, tags, winscope, displayVideo, inputEvents,
                    longTrace, /* targetBuffer = */ 1);

           return startPerfettoWithTextConfig(config.toString());
        } else {
            TraceConfig.Builder config = TraceConfig.newBuilder();
            appendBaseConfigOptions(config, attachToBugreport, longTrace, maxLongTraceSizeMb,
                    maxLongTraceDurationMinutes);

            // This is target_buffer: 0, which is used for ftrace and the ftrace-derived
            // android.gpu.memory.
            appendTraceBuffer(config, targetBuffer0Kb);

            // This is target_buffer: 1, which is used for additional data sources.
            appendTraceBuffer(config, targetBuffer1Kb);

            // This is target_buffer: 2, used for unchanging system information like the packages
            // list.
            appendTraceBuffer(config, SYSTEM_INFO_BUFFER_SIZE_KB);

            // Named buffer for display video (`display_video`). Appended only when the opt-in
            // is enabled, so the default configuration (video off) is byte-for-byte unchanged.
            if (displayVideo && perfettoDataSourceExists(DISPLAY_VIDEO_DATA_SOURCE_NAME)) {
                appendTraceBuffer(config, DISPLAY_VIDEO_BUFFER_SIZE_KB,
                        DISPLAY_VIDEO_BUFFER_NAME);
            }

            appendFtraceConfig(config, tags, apps);

            appendSystemPropertyConfig(config, tags);
            appendPackagesListConfig(config);
            appendAflagsConfig(config);
            appendStatsdConfig(config, tags);
            appendProcStatsConfig(config, tags, /* targetBuffer = */ 1);
            appendAdditionalDataSources(config, tags, winscope, displayVideo, inputEvents,
                    longTrace, /* targetBuffer = */ 1);

            return startPerfettoWithProtoConfig(config.build());
        }
    }

    private TraceConfig.DataSource.Builder dataSource(DataSourceConfig.Builder dataSourceConfig) {
        return TraceConfig.DataSource.newBuilder().setConfig(dataSourceConfig);
    }

    private DataSourceConfig.Builder dataSourceConfig(String name) {
        return DataSourceConfig.newBuilder().setName(name);
    }

    private DataSourceConfig.Builder dataSourceConfig(String name, int targetBuffer) {
        return dataSourceConfig(name).setTargetBuffer(targetBuffer);
    }

    private DataSourceConfig.Builder dataSourceConfig(String name, String targetBufferName) {
        return dataSourceConfig(name).setTargetBufferName(targetBufferName);
    }

    // Convenience method for appending a 'data_sources' that only has a name and a buffer.
    private TraceConfig.Builder appendSimpleDataSource(TraceConfig.Builder config, String name,
            int targetBuffer) {
        return config.addDataSources(dataSource(dataSourceConfig(name, targetBuffer)));
    }

    private TraceConfig.Builder appendSimpleDataSource(TraceConfig.Builder config, String name,
            String targetBufferName) {
        return config.addDataSources(dataSource(dataSourceConfig(name, targetBufferName)));
    }

    private void appendPackagesListConfig(StringBuilder config) {
        config.append("""
                data_sources: {
                  config {
                    name: "android.packages_list"
                    target_buffer: 2
                  }
                }
                """);
    }

    private TraceConfig.Builder appendPackagesListConfig(TraceConfig.Builder config) {
        return appendSimpleDataSource(config, "android.packages_list", 2);
    }

    private void appendAflagsConfig(StringBuilder config) {
        config.append("""
                data_sources: {
                  config {
                    name: "android.aflags"
                    target_buffer: 2
                  }
                }
                """);
    }

    private TraceConfig.Builder appendAflagsConfig(TraceConfig.Builder config) {
        return appendSimpleDataSource(config, "android.aflags", 2);
    }

    private void appendSystemPropertyConfig(StringBuilder config, Collection<String> tags) {
        if (tags.contains(WINDOW_MANAGER_TAG)) {
            config.append("""
                    data_sources: {
                      config {
                        name: "android.system_property"
                        target_buffer: 0
                        android_system_property_config {
                          property_name: "debug.tracing.desktop_mode_visible_tasks"
                        }
                      }
                    }
                    """);
        }
    }

    private TraceConfig.Builder appendSystemPropertyConfig(TraceConfig.Builder config,
            Collection<String> tags) {
        if (tags.contains(WINDOW_MANAGER_TAG)) {
            AndroidSystemPropertyConfig androidSystemPropertyConfig =
                    AndroidSystemPropertyConfig.newBuilder()
                        .addPropertyName("debug.tracing.desktop_mode_visible_tasks")
                        .build();
            return config.addDataSources(dataSource(dataSourceConfig(
                    "android.system_property", 0)
                        .setAndroidSystemPropertyConfig(androidSystemPropertyConfig)));
        } else {
            return config;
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
            config.append("""
                    data_sources: {
                      config {
                        name: "android.statsd"
                        target_buffer: 1
                        statsd_tracing_config {
                    """);

            for (int id : rawPushAtomIds) {
                config.append("      raw_push_atom_id: " + id + "\n");
            }

            config.append("""
                        }
                      }
                    }
                    """);
        }
    }

    private TraceConfig.Builder appendStatsdConfig(TraceConfig.Builder config,
        Collection<String> tags) {
        if (tags.contains(WINDOW_MANAGER_TAG)) {
            StatsdTracingConfig statsdTracingConfig = StatsdTracingConfig.newBuilder()
                    .addRawPushAtomId(DESKTOP_MODE_UI_CHANGED)
                    .addRawPushAtomId(DESKTOP_MODE_SESSION_TASK_UPDATE)
                    .addRawPushAtomId(DESKTOP_MODE_TASK_SIZE_UPDATED)
                    .build();
            return config.addDataSources(dataSource(dataSourceConfig("android.statsd", 1)
                    .setStatsdTracingConfig(statsdTracingConfig)));
        } else {
            return config;
        }
    }

    public boolean stackSampleStart(boolean attachToBugreport) {
        if (isTracingOn()) {
            Log.e(TAG, "Attemping to start stack sampling but perfetto is already active");
            return false;
        } else {
            recoverExistingRecording();
        }

        // Number of cores * 16MiB. 16MiB was chosen as it is the default for Traceur traces.
        int targetBufferKb = Runtime.getRuntime().availableProcessors() * (16 * 1024);
        if (!Flags.useTraceConfigProtos()) {
            StringBuilder config = new StringBuilder();
            appendBaseConfigOptions(config, attachToBugreport, /* longTrace = */ false,
                    /* maxLongTraceSizeMb */ 0, /* maxLongTraceDurationMinutes = */ 0);

            appendTraceBuffer(config, targetBufferKb);

            appendLinuxPerfConfig(config, /* targetBuffer = */ 0);
            appendProcStatsConfig(config, /* tags = */ null, /* targetBuffer = */ 0);

            return startPerfettoWithTextConfig(config.toString());
        } else {
            TraceConfig.Builder config = TraceConfig.newBuilder();
            appendBaseConfigOptions(config, attachToBugreport, /* longTrace = */ false,
                    /* maxLongTraceSizeMb */ 0, /* maxLongTraceDurationMinutes = */ 0);

            appendTraceBuffer(config, targetBufferKb);

            appendLinuxPerfConfig(config, /* targetBuffer = */ 0);
            appendProcStatsConfig(config, /* tags = */ null, /* buffer = */ 0);

            return startPerfettoWithProtoConfig(config.build());
        }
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

        int targetBufferKb =
                Runtime.getRuntime().availableProcessors() * HEAP_DUMP_PER_CPU_BUFFER_SIZE_KB;
        if (!Flags.useTraceConfigProtos()) {
            StringBuilder config = new StringBuilder();

            // A long trace is used to avoid data loss.
            appendBaseConfigOptions(config, attachToBugreport, /* longTrace = */ true,
                    HEAP_DUMP_MAX_LONG_TRACE_SIZE_MB, HEAP_DUMP_MAX_LONG_TRACE_DURATION_MINUTES);

            appendTraceBuffer(config, targetBufferKb);

            appendAndroidJavaHprofConfig(config, processes, continuousDump, dumpIntervalSeconds,
                    /* targetBuffer = */ 0);
            appendProcStatsConfig(config, /* tags = */ null, /* targetBuffer = */ 0);

            return startPerfettoWithTextConfig(config.toString());
        } else {
            TraceConfig.Builder config = TraceConfig.newBuilder();

            // A long trace is used to avoid data loss.
            appendBaseConfigOptions(config, attachToBugreport, /* longTrace = */ true,
                    HEAP_DUMP_MAX_LONG_TRACE_SIZE_MB, HEAP_DUMP_MAX_LONG_TRACE_DURATION_MINUTES);

            appendTraceBuffer(config, targetBufferKb);

            appendAndroidJavaHprofConfig(config, processes, continuousDump, dumpIntervalSeconds,
                    /* targetBuffer = */ 0);
            appendProcStatsConfig(config, /* tags = */ null, /* buffer = */ 0);

            return startPerfettoWithProtoConfig(config.build());
        }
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
        for (TracingServiceState.DataSource dataSource : serviceState.getDataSourcesList()) {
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
        for (TracingServiceState.DataSource dataSource : serviceState.getDataSourcesList()) {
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
        config.append("""
                incremental_state_config {
                  clear_period_ms: 15000
                }
                """);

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
        config.append("""
                priority_boost {
                  policy: POLICY_SCHED_OTHER
                  priority: 10
                }
                """);
    }

    private TraceConfig.Builder appendBaseConfigOptions(TraceConfig.Builder config,
            boolean attachToBugreport, boolean longTrace, int maxLongTraceSizeMb,
            int maxLongTraceDurationMinutes) {
        config.setWriteIntoFile(true)
                // Ensure that we flush ftrace every 30s even if cpus are idle.
                .setFlushPeriodMs(30000)
                // Indicates that Perfetto should notify Traceur if the tracing session's status
                // changes.
                .setNotifyTraceur(true)
                // Allow previous trace contents to be referenced instead of duplicating.
                .setIncrementalStateConfig(
                    IncrementalStateConfig.newBuilder()
                        .setClearPeriodMs(15000))
                // Set priority boost to be applied to the traced process
                // (sched policy: default, priority: same as a foreground app)
                .setPriorityBoost(
                    PriorityBoostConfig.newBuilder()
                        .setPolicy(BoostPolicy.POLICY_SCHED_OTHER)
                        .setPriority(10));


        // If the user has flagged that in-progress trace sessions should be grabbed during
        // bugreports, and BetterBug is present.
        if (attachToBugreport) {
            config.setBugreportScore(500);
        }

        // Add long/short trace-specific options.
        if (longTrace) {
            if (maxLongTraceSizeMb != 0) {
                config.setMaxFileSizeBytes(maxLongTraceSizeMb * MEGABYTES_TO_BYTES);
            }
            if (maxLongTraceDurationMinutes != 0) {
                config.setDurationMs(maxLongTraceDurationMinutes * (int) MINUTES_TO_MILLISECONDS);
            }
            // Default value for long traces to write to file.
            config.setFileWritePeriodMs(1000);
        } else {
            // For short traces, we don't write to the file.
            // So, always use the maximum value here: 7 days.
            config.setFileWritePeriodMs(604800000);
        }
        return config;
    }

    // Specifies an additional buffer of size bufferSizeKb. Data sources can reference specific
    // buffers in the order that they are added by this method, or by name if specified.
    private void appendTraceBuffer(StringBuilder config, int bufferSizeKb) {
        appendTraceBuffer(config, bufferSizeKb, null);
    }

    private void appendTraceBuffer(StringBuilder config, int bufferSizeKb, String name) {
        config.append("""
                buffers {
                  size_kb: %d
                  fill_policy: RING_BUFFER
                """.formatted(bufferSizeKb));
        if (name != null) {
            config.append("  name: \"" + name + "\"\n");
        }
        config.append("}\n");
    }

    // Specifies an additional buffer of size bufferSizeKb. Data sources can reference specific
    // buffers in the order that they are added by this method, or by name if specified.
    private TraceConfig.Builder appendTraceBuffer(TraceConfig.Builder config, int bufferSizeKb) {
        return appendTraceBuffer(config, bufferSizeKb, null);
    }

    private TraceConfig.Builder appendTraceBuffer(TraceConfig.Builder config, int bufferSizeKb,
            String name) {
        BufferConfig.Builder bufferConfig =
                BufferConfig.newBuilder()
                    .setSizeKb(bufferSizeKb)
                    .setFillPolicy(FillPolicy.RING_BUFFER);
        if (name != null) {
            bufferConfig.setName(name);
        }
        return config.addBuffers(bufferConfig);
    }

    // Appends ftrace-related data sources to buffer 0 (linux.ftrace, android.gpu.memory).
    private void appendFtraceConfig(StringBuilder config, Collection<String> tags, boolean apps) {
        config.append("""
                data_sources {
                  config {
                    name: "linux.ftrace"
                    target_buffer: 0
                    ftrace_config {
                      symbolize_ksyms: true
                """);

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
            config.append("""
                          compact_sched {
                            enabled: true
                          }
                    """);
        }

        // These parameters affect only the kernel trace buffer size and how
        // frequently it gets moved into the userspace buffer defined above.
        config.append("""
                      buffer_size_kb: 16384
                    }
                  }
                }

                """);

        // Captures initial counter values, updates are captured in ftrace.
        if (tags.contains(MEMORY_TAG) || tags.contains(GFX_TAG)) {
            config.append("""
                    data_sources: {
                      config {
                        name: "android.gpu.memory"
                        target_buffer: 0
                      }
                    }
                    """);
        }
    }

    // Appends ftrace-related data sources to buffer 0 (linux.ftrace, android.gpu.memory).
    private TraceConfig.Builder appendFtraceConfig(TraceConfig.Builder config,
            Collection<String> tags, boolean apps) {
        FtraceConfig.Builder ftraceConfig = FtraceConfig.newBuilder()
                .setSymbolizeKsyms(true)
                // These parameters affect only the kernel trace buffer size and how
                // frequently it gets moved into the userspace buffer defined above.
                .setBufferSizeKb(16384);
        for (String tag : tags) {
            String cleanTag = tag.replaceAll("[^a-zA-Z0-9_]", "");
            if (!cleanTag.equals(tag)) {
                Log.w(TAG, "Attempting to use an invalid tag: " + tag);
            }
            ftraceConfig.addAtraceCategories(tag);
        }
        if (apps) {
            ftraceConfig.addAtraceApps("*");
        }

        // Request a dense encoding of the common sched events (sched_switch, sched_waking).
        if (tags.contains(SCHED_TAG)) {
            ftraceConfig.setCompactSched(CompactSchedConfig.newBuilder().setEnabled(true));
        }

        // Captures initial counter values, updates are captured in ftrace.
        if (tags.contains(MEMORY_TAG) || tags.contains(GFX_TAG)) {
            appendSimpleDataSource(config, "android.gpu.memory", 0);
        }
        return config.addDataSources(dataSource(dataSourceConfig("linux.ftrace", 0)
                .setFtraceConfig(ftraceConfig)));
    }

    // Appends the linux.process_stats data source to the specified target buffer.
    private void appendProcStatsConfig(StringBuilder config, Collection<String> tags,
            int targetBuffer) {
        boolean tagsContainsMemory = (tags != null) ? tags.contains(MEMORY_TAG) : false;
        // For process association. If the memory tag is enabled, poll periodically instead of just
        // once at the beginning.
        config.append("""
                data_sources {
                  config {
                    name: "linux.process_stats"
                    target_buffer: %d
                    process_stats_config {
                """.formatted(targetBuffer));
        if (tagsContainsMemory) {
            config.append("      proc_stats_poll_ms: 60000\n");
        } else {
            config.append("      scan_all_processes_on_start: true\n");
        }
        config.append("""
                    }
                  }
                }
                """);
    }

    // Appends the linux.process_stats data source to the specified target buffer.
    private TraceConfig.Builder appendProcStatsConfig(TraceConfig.Builder config,
            Collection<String> tags, int buffer) {
        boolean tagsContainsMemory = (tags != null) ? tags.contains(MEMORY_TAG) : false;
        // For process association. If the memory tag is enabled, poll periodically instead of just
        // once at the beginning.
        ProcessStatsConfig.Builder processStatsConfig = ProcessStatsConfig.newBuilder();
        if (tagsContainsMemory) {
            processStatsConfig.setProcStatsPollMs(60000);
        } else {
            processStatsConfig.setScanAllProcessesOnStart(true);
        }
        return config.addDataSources(dataSource(dataSourceConfig("linux.process_stats", buffer)
                .setProcessStatsConfig(processStatsConfig)));
    }

    // Appends the callstack-sampling data source. Sampling frequency is measured in Hz.
    private void appendLinuxPerfConfig(StringBuilder config, int targetBuffer) {
        // PID 0 and the exclude_cmdlines are are known-bad processes that will crash when sampled.
        config.append("""
                data_sources: {
                  config {
                    name: "linux.perf"
                    target_buffer: %d
                    perf_event_config {
                      all_cpus: true
                      sampling_frequency: 100
                      callstack_sampling {
                        scope {
                          exclude_pid: 0
                          exclude_cmdline: "msm_irqbalance"
                          exclude_cmdline: "snapuserd"
                          exclude_cmdline: "apexd"
                          exclude_cmdline: "/vendor/bin/adsprpcd"
                          exclude_cmdline: "/vendor/bin/cdsprpcd"
                        }
                        kernel_frames: true
                      }
                    }
                  }
                }
                """.formatted(targetBuffer));
    }

    // Appends the callstack-sampling data source. Sampling frequency is measured in Hz.
    private TraceConfig.Builder appendLinuxPerfConfig(TraceConfig.Builder config,
            int targetBuffer) {
        // PID 0 and the exclude_cmdlines are are known-bad processes that will crash when sampled.
        PerfEventConfig.Scope scope = PerfEventConfig.Scope.newBuilder()
                .addExcludePid(0)
                .addExcludeCmdline("msm_irqbalance")
                .addExcludeCmdline("snapuserd")
                .addExcludeCmdline("apexd")
                .addExcludeCmdline("/vendor/bin/adsprpcd")
                .addExcludeCmdline("/vendor/bin/cdsprpcd")
                .build();
        PerfEventConfig.CallstackSampling callstackSampling =
                PerfEventConfig.CallstackSampling.newBuilder()
                    .setScope(scope)
                    .setKernelFrames(true)
                    .build();
        PerfEventConfig perfEventConfig = PerfEventConfig.newBuilder()
                .setAllCpus(true)
                .setSamplingFrequency(100)
                .setCallstackSampling(callstackSampling)
                .build();
        return config.addDataSources(dataSource(dataSourceConfig("linux.perf", targetBuffer)
                .setPerfEventConfig(perfEventConfig)));
    }

    // Appends the heap dump data source.
    private void appendAndroidJavaHprofConfig(StringBuilder config, Collection<String> processes,
            boolean continuousDump, int dumpIntervalSeconds, int targetBuffer) {
        config.append("""
                data_sources: {
                  config: {
                    name: "android.java_hprof"
                    target_buffer: %d
                    java_hprof_config: {
                """.formatted(targetBuffer));
        for (String process : processes) {
            config.append("      process_cmdline: \"" + process + "\"\n");
        }
        config.append("      dump_smaps: true\n");
        if (continuousDump) {
            config.append("""
                          continuous_dump_config: {
                            dump_phase_ms: 0
                            dump_interval_ms: %d
                          }
                    """.formatted(dumpIntervalSeconds * SECONDS_TO_MILLISECONDS));
        }
        config.append("""
                    }
                  }
                }
                """);
    }

    // Appends the heap dump data source.
    private TraceConfig.Builder appendAndroidJavaHprofConfig(TraceConfig.Builder config,
            Collection<String> processes, boolean continuousDump, int dumpIntervalSeconds,
            int targetBuffer) {
        JavaHprofConfig.Builder javaHprofConfig = JavaHprofConfig.newBuilder()
                .setDumpSmaps(true);
        for (String process : processes) {
            javaHprofConfig.addProcessCmdline(process);
        }
        if (continuousDump) {
            JavaHprofConfig.ContinuousDumpConfig continuousDumpConfig =
                    JavaHprofConfig.ContinuousDumpConfig.newBuilder()
                        .setDumpPhaseMs(0)
                        .setDumpIntervalMs(dumpIntervalSeconds * (int) SECONDS_TO_MILLISECONDS)
                        .build();
            javaHprofConfig.setContinuousDumpConfig(continuousDumpConfig);
        }
        return config.addDataSources(dataSource(dataSourceConfig("android.java_hprof", targetBuffer)
                  .setJavaHprofConfig(javaHprofConfig)));
    }

    // Appends additional data sources to the specified extra buffer based on enabled trace tags.
    private void appendAdditionalDataSources(StringBuilder config, Collection<String> tags,
            boolean winscope, boolean displayVideo, boolean inputEvents, boolean longTrace,
            int targetBuffer) {
        if (displayVideo && perfettoDataSourceExists(DISPLAY_VIDEO_DATA_SOURCE_NAME)) {
            config.append("""
                    data_sources: {
                      config {
                        name: "%s"
                        target_buffer_name: "%s"
                      }
                    }
                    """.formatted(DISPLAY_VIDEO_DATA_SOURCE_NAME, DISPLAY_VIDEO_BUFFER_NAME));
        }
        if (tags.contains(POWER_TAG)) {
            config.append("""
                    data_sources: {
                      config {
                        name: "android.power"
                        target_buffer: %d
                        android_power_config {
                    """.formatted(targetBuffer));
            if (longTrace) {
                config.append("      battery_poll_ms: 5000\n");
            } else {
                config.append("      battery_poll_ms: 1000\n");
            }
            config.append("""
                          collect_power_rails: true
                          battery_counters: BATTERY_COUNTER_CAPACITY_PERCENT
                          battery_counters: BATTERY_COUNTER_CHARGE
                          battery_counters: BATTERY_COUNTER_CURRENT
                        }
                      }
                    }
                    """);
        }

        if (tags.contains(SYS_STATS_TAG)) {
            config.append("""
                    data_sources: {
                      config {
                        name: "linux.sys_stats"
                        target_buffer: %d
                        sys_stats_config {
                          meminfo_period_ms: 1000
                          psi_period_ms: 1000
                          vmstat_period_ms: 1000
                          buddyinfo_period_ms: 1000
                        }
                      }
                    }
                    """.formatted(targetBuffer));
        }

        if (tags.contains(LOG_TAG)) {
            config.append("""
                    data_sources: {
                      config {
                        name: "android.log"
                        target_buffer: %d
                      }
                    }
                    """.formatted(targetBuffer));
        }

        if (tags.contains(CPU_TAG)) {
            appendLinuxPerfConfig(config, /* targetBuffer = */ 1);
        }

        if (tags.contains(GFX_TAG)) {
            config.append("""
                    data_sources: {
                      config {
                        name: "android.surfaceflinger.frametimeline"
                        target_buffer: %d
                      }
                    }
                    """.formatted(targetBuffer));
        }

        if (tags.contains(CAMERA_TAG)) {
            config.append("""
                    data_sources: {
                      config {
                        name: "android.hardware.camera"
                        target_buffer: %d
                      }
                    }
                    """.formatted(targetBuffer));
        }

        if (tags.contains(NETWORK_TAG)) {
            config.append("""
                    data_sources: {
                      config {
                        name: "android.network_packets"
                        target_buffer: %d
                        network_packet_trace_config {
                          poll_ms: 250
                        }
                      }
                    }
                    """.formatted(targetBuffer));
        }

        // Also enable Chrome events when the WebView tag is enabled.
        if (tags.contains(WEBVIEW_TAG)) {
            String chromeTraceConfig =  "{" +
                "\\\"record_mode\\\":\\\"record-continuously\\\"," +
                "\\\"included_categories\\\":[\\\"*\\\"]" +
                "}";
            config.append("""
                    data_sources: {
                      config {
                        name: "track_event"
                        target_buffer: %1$d
                        chrome_config {
                          trace_config: "%2$s"
                        }
                        track_event_config {
                          enabled_categories: "*"
                          enabled_categories: "__metadata"
                          timestamp_unit_multiplier: 1000
                          filter_debug_annotations: false
                          enable_thread_time_sampling: true
                          filter_dynamic_event_names: false
                        }
                      }
                    }
                    data_sources: {
                      config {
                        name: "org.chromium.trace_metadata"
                        target_buffer: %1$d
                        chrome_config {
                          trace_config: "%2$s"
                        }
                      }
                    }
                    """.formatted(targetBuffer, chromeTraceConfig));
        }

        if (winscope) {
            config.append("""
                    data_sources: {
                      config {
                        name: "android.inputmethod"
                        target_buffer: %1$d
                      }
                    }
                    data_sources: {
                      config {
                        name: "android.surfaceflinger.layers"
                        target_buffer: %1$d
                        surfaceflinger_layers_config: {
                          mode: MODE_ACTIVE
                          trace_flags: TRACE_FLAG_INPUT
                          trace_flags: TRACE_FLAG_COMPOSITION
                          trace_flags: TRACE_FLAG_VIRTUAL_DISPLAYS
                        }
                      }
                    }
                    data_sources: {
                      config {
                        name: "android.surfaceflinger.transactions"
                        target_buffer: %1$d
                        surfaceflinger_transactions_config: {
                          mode: MODE_ACTIVE
                        }
                      }
                    }
                    data_sources: {
                      config {
                        name: "com.android.wm.shell.transition"
                        target_buffer: %1$d
                      }
                    }
                    data_sources: {
                      config {
                        name: "android.protolog"
                        target_buffer: %1$d
                        protolog_config: {
                          tracing_mode: ENABLE_ALL
                        }
                      }
                    }
                    data_sources: {
                      config {
                        name: "android.viewcapture"
                        target_buffer: %1$d
                      }
                    }
                    data_sources: {
                      config {
                        name: "android.windowmanager"
                        target_buffer: %1$d
                      }
                    }
                    """.formatted(targetBuffer));

            if (inputEvents) {
                // Because the user has explicitly enabled input tracing, record all input events
                // except those going to secure windows.
                config.append("""
                        data_sources {
                          config {
                            name: "android.input.inputevent"
                            target_buffer: 1
                            android_input_event_config {
                              mode: TRACE_MODE_USE_RULES
                              rules {
                                trace_level: TRACE_LEVEL_NONE
                                match_secure: true
                              }
                              rules {
                                trace_level: TRACE_LEVEL_COMPLETE
                              }
                              trace_evdev_events: true
                              trace_dispatcher_input_events: true
                              trace_dispatcher_window_dispatch: true
                            }
                          }
                        }
                        """);
            } else {
                config.append("""
                        data_sources {
                          config {
                            name: "android.input.inputevent"
                            target_buffer: 1
                            android_input_event_config {
                              mode: TRACE_MODE_USE_RULES
                              rules {
                                trace_level: TRACE_LEVEL_NONE
                                match_secure: true
                              }
                              rules {
                                trace_level: TRACE_LEVEL_COMPLETE
                                match_all_packages: "com.android.shell"
                                match_all_packages: "com.android.systemui"
                                match_all_packages: "com.android.launcher3"
                                match_all_packages: "com.android.settings"
                                match_ime_connection_active: false
                              }
                              rules {
                                trace_level: TRACE_LEVEL_REDACTED
                              }
                              trace_dispatcher_input_events: true
                              trace_dispatcher_window_dispatch: true
                            }
                          }
                        }
                        """);
            }
        }

        // Enable Wattson minimum configs when Wattson tag is enabled.
        if (tags.contains(WATTSON_TAG)) {
            config.append("""
                    data_sources: {
                      config {
                        name: "linux.sys_stats"
                        sys_stats_config {
                          cpufreq_period_ms: 100000000
                          cpuidle_period_ms: 100000000
                        }
                      }
                    }
                    data_sources: {
                      config {
                        name: "linux.ftrace"
                        ftrace_config {
                          ftrace_events: "cpuhp/cpuhp_enter"
                          ftrace_events: "cpuhp/cpuhp_exit"
                          ftrace_events: "cpuhp/cpuhp_multi_enter"
                          ftrace_events: "devfreq/devfreq_frequency"
                          ftrace_events: "ftrace/print"
                          ftrace_events: "power/cpu_frequency"
                          ftrace_events: "power/cpu_idle"
                          ftrace_events: "power/suspend_resume"
                          ftrace_events: "sched/sched_switch"
                        }
                      }
                    }
                    """);
        }

        if (tags.contains(MESSAGEQUEUE_TAG)) {
            config.append("""
                    data_sources: {
                      config {
                        name: "track_event"
                        target_buffer: %d
                        track_event_config {
                          enabled_categories: "mq"
                        }
                      }
                    }
                    """.formatted(targetBuffer));
        }
    }

    // Appends additional data sources to the specified extra buffer based on enabled trace tags.
    private TraceConfig.Builder appendAdditionalDataSources(TraceConfig.Builder config,
            Collection<String> tags, boolean winscope, boolean displayVideo, boolean inputEvents,
            boolean longTrace, int targetBuffer) {
        if (displayVideo && perfettoDataSourceExists(DISPLAY_VIDEO_DATA_SOURCE_NAME)) {
            appendSimpleDataSource(config,
                    DISPLAY_VIDEO_DATA_SOURCE_NAME, DISPLAY_VIDEO_BUFFER_NAME);
        }

        if (tags.contains(POWER_TAG)) {
            AndroidPowerConfig androidPowerConfig = AndroidPowerConfig.newBuilder()
                    .setCollectPowerRails(true)
                    .addBatteryCounters(BatteryCounters.BATTERY_COUNTER_CAPACITY_PERCENT)
                    .addBatteryCounters(BatteryCounters.BATTERY_COUNTER_CHARGE)
                    .addBatteryCounters(BatteryCounters.BATTERY_COUNTER_CURRENT)
                    .setBatteryPollMs(longTrace ? 5000 : 1000)
                    .build();
            config.addDataSources(dataSource(dataSourceConfig("android.power", targetBuffer)
                    .setAndroidPowerConfig(androidPowerConfig)));
        }

        if (tags.contains(SYS_STATS_TAG)) {
            SysStatsConfig sysStatsConfig = SysStatsConfig.newBuilder()
                    .setMeminfoPeriodMs(1000)
                    .setPsiPeriodMs(1000)
                    .setVmstatPeriodMs(1000)
                    .setBuddyinfoPeriodMs(1000)
                    .build();
            config.addDataSources(dataSource(dataSourceConfig("linux.sys_stats", targetBuffer)
                    .setSysStatsConfig(sysStatsConfig)));
        }

        if (tags.contains(LOG_TAG)) {
            appendSimpleDataSource(config, "android.log", targetBuffer);
        }

        if (tags.contains(CPU_TAG)) {
            appendLinuxPerfConfig(config, 1);
        }

        if (tags.contains(GFX_TAG)) {
            appendSimpleDataSource(config, "android.surfaceflinger.frametimeline", targetBuffer);
        }

        if (tags.contains(CAMERA_TAG)) {
            appendSimpleDataSource(config, "android.hardware.camera", targetBuffer);
        }

        if (tags.contains(NETWORK_TAG)) {
            NetworkPacketTraceConfig networkPackageTraceConfig =
                    NetworkPacketTraceConfig.newBuilder()
                        .setPollMs(250)
                        .build();
            config.addDataSources(dataSource(dataSourceConfig(
                    "android.network_packets", targetBuffer)
                        .setNetworkPacketTraceConfig(networkPackageTraceConfig)));
        }

        // Also enable Chrome events when the WebView tag is enabled.
        if (tags.contains(WEBVIEW_TAG)) {
            String chromeTraceConfig = "{" +
                    "\"record_mode\":\"record-continuously\"," +
                    "\"included_categories\":[\"*\"]" +
                    "}";
            ChromeConfig chromeConfig = ChromeConfig.newBuilder()
                    .setTraceConfig(chromeTraceConfig)
                    .build();
            config.addDataSources(dataSource(dataSourceConfig(
                    "org.chromium.trace_metadata", targetBuffer)
                        .setChromeConfig(chromeConfig)));

            TrackEventConfig trackEventConfig = TrackEventConfig.newBuilder()
                    .addEnabledCategories("*")
                    .addEnabledCategories("__metadata")
                    .setTimestampUnitMultiplier(1000)
                    .setFilterDebugAnnotations(false)
                    .setEnableThreadTimeSampling(true)
                    .setFilterDynamicEventNames(false)
                    .build();
            config.addDataSources(dataSource(dataSourceConfig(
                    "track_event", targetBuffer)
                        .setChromeConfig(chromeConfig)
                        .setTrackEventConfig(trackEventConfig)));
        }

        if (winscope) {
            SurfaceFlingerLayersConfig sfLayersConfig =
                  SurfaceFlingerLayersConfig.newBuilder()
                      .setMode(SurfaceFlingerLayersConfig.Mode.MODE_ACTIVE)
                      .addTraceFlags(TraceFlag.TRACE_FLAG_INPUT)
                      .addTraceFlags(TraceFlag.TRACE_FLAG_COMPOSITION)
                      .addTraceFlags(TraceFlag.TRACE_FLAG_VIRTUAL_DISPLAYS)
                      .build();
            config.addDataSources(dataSource(dataSourceConfig(
                    "android.surfaceflinger.layers", targetBuffer)
                        .setSurfaceflingerLayersConfig(sfLayersConfig)));

            SurfaceFlingerTransactionsConfig sfTransactionsConfig =
                    SurfaceFlingerTransactionsConfig.newBuilder()
                      .setMode(SurfaceFlingerTransactionsConfig.Mode.MODE_ACTIVE)
                      .build();
            config.addDataSources(dataSource(dataSourceConfig(
                    "android.surfaceflinger.transactions", targetBuffer)
                        .setSurfaceflingerTransactionsConfig(sfTransactionsConfig)));

            ProtoLogConfig protoLogConfig = ProtoLogConfig.newBuilder()
                    .setTracingMode(TracingMode.ENABLE_ALL)
                    .build();
            config.addDataSources(dataSource(dataSourceConfig(
                    "android.protolog", targetBuffer)
                        .setProtologConfig(protoLogConfig)));

            appendSimpleDataSource(config, "android.inputmethod", targetBuffer);
            appendSimpleDataSource(config, "com.android.wm.shell.transition", targetBuffer);
            appendSimpleDataSource(config, "android.viewcapture", targetBuffer);
            appendSimpleDataSource(config, "android.windowmanager", targetBuffer);

            AndroidInputEventConfig.Builder androidInputEventConfig =
                    AndroidInputEventConfig.newBuilder()
                        .setMode(TraceMode.TRACE_MODE_USE_RULES)
                        .addRules(TraceRule.newBuilder()
                            .setTraceLevel(TraceLevel.TRACE_LEVEL_NONE)
                            .setMatchSecure(true))
                        .setTraceDispatcherInputEvents(true)
                       .setTraceDispatcherWindowDispatch(true);
            if (inputEvents) {
                // Because the user has explicitly enabled input tracing, record all input events
                // except those going to secure windows.
                androidInputEventConfig
                        .addRules(TraceRule.newBuilder()
                            .setTraceLevel(TraceLevel.TRACE_LEVEL_COMPLETE))
                        .setTraceEvdevEvents(true);
            } else {
                androidInputEventConfig
                        .addRules(TraceRule.newBuilder()
                            .setTraceLevel(TraceLevel.TRACE_LEVEL_COMPLETE)
                            .addMatchAllPackages("com.android.shell")
                            .addMatchAllPackages("com.android.systemui")
                            .addMatchAllPackages("com.android.launcher3")
                            .addMatchAllPackages("com.android.settings")
                            .setMatchImeConnectionActive(false))
                        .addRules(TraceRule.newBuilder()
                            .setTraceLevel(TraceLevel.TRACE_LEVEL_REDACTED));
            }
            config.addDataSources(dataSource(dataSourceConfig(
                    "android.input.inputevent", 1)
                        .setAndroidInputEventConfig(androidInputEventConfig)));
        }

        // Enable Wattson minimum configs when Wattson tag is enabled.
        if (tags.contains(WATTSON_TAG)) {
            SysStatsConfig sysStatsConfig = SysStatsConfig.newBuilder()
                    .setCpufreqPeriodMs(100000000)
                    .setCpuidlePeriodMs(100000000)
                    .build();
            config.addDataSources(dataSource(dataSourceConfig("linux.sys_stats")
                    .setSysStatsConfig(sysStatsConfig)));

            FtraceConfig ftraceConfig = FtraceConfig.newBuilder()
                    .addFtraceEvents("cpuhp/cpuhp_enter")
                    .addFtraceEvents("cpuhp/cpuhp_exit")
                    .addFtraceEvents("cpuhp/cpuhp_multi_enter")
                    .addFtraceEvents("devfreq/devfreq_frequency")
                    .addFtraceEvents("ftrace/print")
                    .addFtraceEvents("power/cpu_frequency")
                    .addFtraceEvents("power/cpu_idle")
                    .addFtraceEvents("power/suspend_resume")
                    .addFtraceEvents("sched/sched_switch")
                    .build();
            config.addDataSources(dataSource(dataSourceConfig("linux.ftrace")
                    .setFtraceConfig(ftraceConfig)));
        }

        if (tags.contains(MESSAGEQUEUE_TAG)) {
            TrackEventConfig trackEventConfig = TrackEventConfig.newBuilder()
                    .addEnabledCategories("mq")
                    .build();
            config.addDataSources(dataSource(dataSourceConfig("track_event", targetBuffer)
                    .setTrackEventConfig(trackEventConfig)));
        }

        return config;
    }
}

