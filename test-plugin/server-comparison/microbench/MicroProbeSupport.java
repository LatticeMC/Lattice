package com.latticemc.microbench;

import com.sun.management.ThreadMXBean;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;

/** 独立 JVM 初筛的计时和消费边界，结果不能替代实服验收。 */
public final class MicroProbeSupport {
    private static volatile long sink;
    private static final PrintStream OUTPUT = new PrintStream(
        new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);

    private MicroProbeSupport() {}

    @FunctionalInterface
    public interface Batch {
        long run() throws Throwable;
    }

    public static void layout(String json) {
        OUTPUT.println("HOTSPOT_LAYOUT " + json);
    }

    public static void run(String variant, String scenario, int warmups, int samples,
                           long durationMs, int operationsPerBatch, Batch batch) throws Throwable {
        if (warmups < 1 || samples < 1 || durationMs < 1 || operationsPerBatch < 1) {
            throw new IllegalArgumentException("warmups, samples, durationMs and operationsPerBatch must be positive");
        }
        long durationNs = Math.multiplyExact(durationMs, 1_000_000L);
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        boolean cpu = bean.isCurrentThreadCpuTimeSupported();
        boolean allocation = bean.isThreadAllocatedMemorySupported();
        if (cpu) bean.setThreadCpuTimeEnabled(true);
        if (allocation) bean.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        for (int iteration = 0; iteration < warmups + samples; iteration++) {
            long bytesBefore = allocation ? bean.getThreadAllocatedBytes(thread) : 0;
            long cpuBefore = cpu ? bean.getCurrentThreadCpuTime() : 0;
            long start = System.nanoTime();
            long elapsed;
            long batches = 0;
            long checksum = 0;
            do {
                checksum += batch.run();
                batches++;
                // 逐批消费，避免只保留最后一次读取。volatile 写入成本包含在测量中。
                sink = checksum;
                elapsed = System.nanoTime() - start;
            } while (elapsed < durationNs);
            long cpuNs = cpu ? bean.getCurrentThreadCpuTime() - cpuBefore : -1;
            long allocatedBytes = allocation ? bean.getThreadAllocatedBytes(thread) - bytesBefore : -1;
            String phase = iteration < warmups ? "warmup" : "measurement";
            int sample = iteration < warmups ? iteration : iteration - warmups;
            OUTPUT.printf(java.util.Locale.ROOT,
                "HOTSPOT_SAMPLE {\"variant\":\"%s\",\"scenario\":\"%s\",\"phase\":\"%s\","
                    + "\"iteration\":%d,\"operations\":%d,\"elapsedNs\":%d,\"cpuNs\":%d,"
                    + "\"allocatedBytes\":%d,\"checksum\":%d}%n",
                variant, scenario, phase, sample, Math.multiplyExact(batches, operationsPerBatch),
                elapsed, cpuNs, allocatedBytes, checksum);
        }
    }
}
