package org.purpurmc.testplugin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import com.destroystokyo.paper.event.server.ServerTickStartEvent;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SchedulingBenchmarkCommandTest {
    @TempDir Path directory;

    private SchedulingBenchmarkCommand command(Path output) {
        return command(output, new AtomicLong(100)::getAndIncrement);
    }

    private SchedulingBenchmarkCommand command(Path output, LongSupplier cpu) {
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(output.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        AtomicLong nanos = new AtomicLong(1000);
        return new SchedulingBenchmarkCommand(plugin, cpu, () -> nanos.addAndGet(10), () -> 1234);
    }

    private SchedulingBenchmarkCommand command(Path output, LongSupplier cpu, LongSupplier mainCpu, LongSupplier allocated,
                                                Supplier<SchedulingBenchmarkCommand.GcCounters> gc) {
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(output.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        AtomicLong nanos = new AtomicLong(1000);
        return new SchedulingBenchmarkCommand(plugin, cpu, () -> nanos.addAndGet(10), () -> 1234, mainCpu, allocated, gc);
    }

    private static void record(SchedulingBenchmarkCommand command, CommandSender sender) {
        assertTrue(command.execute(sender, "schedulingbench", new String[]{"start", "20"}));
        command.onTick(new ServerTickEndEvent(100, 999, 0)); // Command's tick is excluded.
        for (int i = 0; i < 20; i++) {
            // A deliberate event gap must survive in the CSV, never be synthesized away.
            command.onTickStart(new ServerTickStartEvent(101 + i * 2));
            command.onTick(new ServerTickEndEvent(101 + i * 2, i + 1, 0));
        }
    }

    @Test void recordsActualTicksAndDoesNotOverwriteAfterRestart() throws Exception {
        CommandSender sender = mock(CommandSender.class);
        SchedulingBenchmarkCommand first = command(directory);
        record(first, sender);
        first.execute(sender, "schedulingbench", new String[]{"status"});
        verify(sender).sendMessage(contains("complete ticks=20 first=101 last=139 mean=10.500000 median=10.500000 p95=19.000000 p99=20.000000"));
        record(command(directory), sender);
        try (var files = Files.list(directory)) {
            var outputs = files.toList();
            assertEquals(2, outputs.size());
            for (Path output : outputs) {
                var rows = Files.readAllLines(output);
                assertEquals(21, rows.size());
                assertEquals("101,1.0,measurement,1010,1020,1234,1010", rows.get(1));
                assertEquals("139,20.0,measurement,1390,1400,1234,1010", rows.get(20));
            }
        }
    }

    @Test void rejectsInvalidCountsAndConcurrentCensus() {
        CommandSender sender = mock(CommandSender.class);
        SchedulingBenchmarkCommand command = command(directory);
        for (String count : new String[]{"invalid", "19", "72001"}) {
            assertFalse(command.execute(sender, "schedulingbench", new String[]{"start", count}));
        }
        assertTrue(command.execute(sender, "schedulingbench", new String[]{"start", "20"}));
        assertFalse(command.execute(sender, "schedulingbench", new String[]{"start", "20"}));
        assertFalse(command.execute(sender, "schedulingbench", new String[]{"census"}));
        verify(sender).sendMessage("Census is unavailable while recording");
    }

    @Test void commandBetweenTicksIncludesTheNextFullTick() throws Exception {
        SchedulingBenchmarkCommand command = command(directory);
        CommandSender sender = mock(CommandSender.class);
        command.onTickStart(new ServerTickStartEvent(100));
        command.onTick(new ServerTickEndEvent(100, 999, 0));
        assertTrue(command.execute(sender, "schedulingbench", new String[]{"start", "20"}));
        for (int tick = 101; tick <= 120; tick++) {
            command.onTickStart(new ServerTickStartEvent(tick));
            command.onTick(new ServerTickEndEvent(tick, 1, 0));
        }
        command.execute(sender, "schedulingbench", new String[]{"status"});
        verify(sender).sendMessage(contains("complete ticks=20 first=101 last=120"));
    }

    @Test void reportsOutputFailureInsteadOfCompletion() throws Exception {
        Path file = Files.createFile(directory.resolve("not-a-directory"));
        SchedulingBenchmarkCommand command = command(file);
        CommandSender sender = mock(CommandSender.class);
        record(command, sender);
        command.execute(sender, "schedulingbench", new String[]{"status"});
        verify(sender).sendMessage("failed java.nio.file.FileAlreadyExistsException: " + file);
    }

    @Test void fixedSettlingRetainsRawTicksAndAlignsCpuWithMeasurement() throws Exception {
        LongSupplier cpu = mock(LongSupplier.class);
        when(cpu.getAsLong()).thenReturn(100L, 450L);
        LongSupplier mainCpu = mock(LongSupplier.class);
        when(mainCpu.getAsLong()).thenReturn(1_000L, 1_450L);
        LongSupplier allocated = mock(LongSupplier.class);
        when(allocated.getAsLong()).thenReturn(2_000L, 4_000L);
        Supplier<SchedulingBenchmarkCommand.GcCounters> gc = mock(Supplier.class);
        when(gc.get()).thenReturn(new SchedulingBenchmarkCommand.GcCounters(5L, 20L),
            new SchedulingBenchmarkCommand.GcCounters(7L, 45L));
        SchedulingBenchmarkCommand command = command(directory, cpu, mainCpu, allocated, gc);
        CommandSender sender = mock(CommandSender.class);
        assertTrue(command.execute(sender, "schedulingbench", new String[]{"start", "20", "2"}));
        command.onTick(new ServerTickEndEvent(100, 999, 0));
        for (int i = 0; i < 22; i++) {
            command.onTickStart(new ServerTickStartEvent(101 + i));
            // A duplicate start event must not resample the first boundary.
            command.onTickStart(new ServerTickStartEvent(101 + i));
            if (i < 2) verifyNoInteractions(cpu, mainCpu, allocated, gc);
            command.onTick(new ServerTickEndEvent(101 + i, i < 2 ? 100 : i - 1, 0));
            // A duplicate end event must not advance the measurement.
            command.onTick(new ServerTickEndEvent(101 + i, 999, 0));
            int reads = i < 2 ? 0 : i < 21 ? 1 : 2;
            verify(cpu, times(reads)).getAsLong();
            verify(mainCpu, times(reads)).getAsLong();
            verify(allocated, times(reads)).getAsLong();
            verify(gc, times(reads)).get();
        }
        command.execute(sender, "schedulingbench", new String[]{"status"});
        verify(sender).sendMessage(contains("complete ticks=20 first=103 last=122 mean=10.500000 median=10.500000 p95=19.000000 p99=20.000000"));
        verify(sender).sendMessage(contains("settleTicks=2 allTicks=22 allFirst=101 allmean=18.636364"));
        verify(sender).sendMessage(contains("processCpuNs=350 elapsedNs=390 mainThreadCpuNs=450"
            + " mainThreadAllocatedBytes=2000 gcCollections=2 gcMillis=25"));
        try (var files = Files.list(directory)) {
            var rows = Files.readAllLines(files.findFirst().orElseThrow());
            assertEquals(23, rows.size());
            assertEquals("101,100.0,settling,1010,1020,1234,1010", rows.get(1));
            assertEquals("103,1.0,measurement,1050,1060,1234,1010", rows.get(3));
            assertEquals("122,20.0,measurement,1430,1440,1234,1010", rows.get(22));
        }
    }

    @Test void rejectsInvalidSettlingAndReportsUnavailableCpu() {
        CommandSender sender = mock(CommandSender.class);
        SchedulingBenchmarkCommand command = command(directory, () -> -1);
        for (String settle : new String[]{"-1", "72001", "invalid"}) {
            assertFalse(command.execute(sender, "schedulingbench", new String[]{"start", "20", settle}));
        }
        record(command, sender);
        command.execute(sender, "schedulingbench", new String[]{"status"});
        verify(sender).sendMessage(contains("processCpuNs=NA"));
        verify(sender).sendMessage(contains("mainThreadCpuNs=NA mainThreadAllocatedBytes=NA gcCollections=NA gcMillis=NA"));
    }

    @Test void thresholdCountsAreStrictAndDoNotReplacePercentiles() {
        SchedulingBenchmarkCommand command = command(directory);
        CommandSender sender = mock(CommandSender.class);
        assertTrue(command.execute(sender, "schedulingbench", new String[]{"start", "20"}));
        double[] values = {15, 25, 50, 100, 101};
        for (int i = 0; i < 20; i++) {
            command.onTickStart(new ServerTickStartEvent(i));
            command.onTick(new ServerTickEndEvent(i, values[i % 5], 0));
        }
        command.execute(sender, "schedulingbench", new String[]{"status"});
        verify(sender).sendMessage(contains("p99=101.000000 gt15=16 gt25=12 gt50=8 gt100=4"));
    }

    @Test void backwardsCpuClockIsNotReportedAsNegativeCpuUsage() {
        LongSupplier cpu = mock(LongSupplier.class);
        when(cpu.getAsLong()).thenReturn(500L, 100L);
        CommandSender sender = mock(CommandSender.class);
        SchedulingBenchmarkCommand command = command(directory, cpu);
        record(command, sender);
        command.execute(sender, "schedulingbench", new String[]{"status"});
        verify(sender).sendMessage(contains("processCpuNs=NA"));
        verify(cpu, times(2)).getAsLong();
    }

    @Test void unavailableOrBackwardsCountersAreReportedAsNa() {
        for (long[] readings : new long[][]{{-1L, 10L}, {10L, -1L}, {10L, 9L}}) {
            LongSupplier mainCpu = mock(LongSupplier.class);
            when(mainCpu.getAsLong()).thenReturn(readings[0], readings[1]);
            LongSupplier allocated = mock(LongSupplier.class);
            when(allocated.getAsLong()).thenReturn(readings[0], readings[1]);
            Supplier<SchedulingBenchmarkCommand.GcCounters> gc = mock(Supplier.class);
            when(gc.get()).thenReturn(new SchedulingBenchmarkCommand.GcCounters(readings[0], readings[0]),
                new SchedulingBenchmarkCommand.GcCounters(readings[1], readings[1]));
            SchedulingBenchmarkCommand command = command(directory, () -> 100L, mainCpu, allocated, gc);
            CommandSender sender = mock(CommandSender.class);
            record(command, sender);
            command.execute(sender, "schedulingbench", new String[]{"status"});
            verify(sender).sendMessage(contains("mainThreadCpuNs=NA mainThreadAllocatedBytes=NA gcCollections=NA gcMillis=NA"));
        }
    }

    @Test void zeroCounterDifferencesRemainValid() {
        SchedulingBenchmarkCommand command = command(directory, () -> 100L, () -> 0L, () -> 0L,
            () -> new SchedulingBenchmarkCommand.GcCounters(0L, 0L));
        CommandSender sender = mock(CommandSender.class);
        record(command, sender);
        command.execute(sender, "schedulingbench", new String[]{"status"});
        verify(sender).sendMessage(contains("mainThreadCpuNs=0 mainThreadAllocatedBytes=0 gcCollections=0 gcMillis=0"));
    }

    @Test void supportedThreadCountersAreEnabledOnceAndReadFromCurrentThread() {
        for (boolean enabled : new boolean[]{false, true}) {
            com.sun.management.ThreadMXBean threads = mock(com.sun.management.ThreadMXBean.class);
            when(threads.isCurrentThreadCpuTimeSupported()).thenReturn(true);
            when(threads.isThreadCpuTimeEnabled()).thenReturn(enabled);
            when(threads.isThreadAllocatedMemorySupported()).thenReturn(true);
            when(threads.isThreadAllocatedMemoryEnabled()).thenReturn(enabled);
            when(threads.getCurrentThreadCpuTime()).thenReturn(123L);
            when(threads.getThreadAllocatedBytes(Thread.currentThread().threadId())).thenReturn(456L);

            LongSupplier cpu = SchedulingBenchmarkCommand.mainThreadCpuClock(threads);
            LongSupplier allocated = SchedulingBenchmarkCommand.mainThreadAllocatedBytesClock(threads);
            verify(threads, times(enabled ? 0 : 1)).setThreadCpuTimeEnabled(true);
            verify(threads, times(enabled ? 0 : 1)).setThreadAllocatedMemoryEnabled(true);
            verify(threads, never()).getCurrentThreadCpuTime();
            verify(threads, never()).getThreadAllocatedBytes(anyLong());
            assertEquals(123L, cpu.getAsLong());
            assertEquals(456L, allocated.getAsLong());
            verify(threads).getCurrentThreadCpuTime();
            verify(threads).getThreadAllocatedBytes(Thread.currentThread().threadId());
        }
    }

    @Test void unsupportedThreadCountersAreUnavailableWithoutReadingOrEnabling() {
        ThreadMXBean threads = mock(ThreadMXBean.class);
        assertEquals(-1L, SchedulingBenchmarkCommand.mainThreadCpuClock(threads).getAsLong());
        assertEquals(-1L, SchedulingBenchmarkCommand.mainThreadAllocatedBytesClock(threads).getAsLong());
        verify(threads, never()).setThreadCpuTimeEnabled(anyBoolean());
        verify(threads, never()).getCurrentThreadCpuTime();

        com.sun.management.ThreadMXBean allocation = mock(com.sun.management.ThreadMXBean.class);
        assertEquals(-1L, SchedulingBenchmarkCommand.mainThreadAllocatedBytesClock(allocation).getAsLong());
        verify(allocation, never()).setThreadAllocatedMemoryEnabled(anyBoolean());
        verify(allocation, never()).getThreadAllocatedBytes(anyLong());
    }

    @Test void gcCountersSumCollectorsAndKeepUnavailableMetricsSeparate() {
        GarbageCollectorMXBean first = mock(GarbageCollectorMXBean.class);
        when(first.getCollectionCount()).thenReturn(2L);
        when(first.getCollectionTime()).thenReturn(5L);
        GarbageCollectorMXBean second = mock(GarbageCollectorMXBean.class);
        when(second.getCollectionCount()).thenReturn(3L);
        when(second.getCollectionTime()).thenReturn(7L);
        Supplier<SchedulingBenchmarkCommand.GcCounters> gc = SchedulingBenchmarkCommand.garbageCollectionClock(List.of(first, second));
        assertEquals(new SchedulingBenchmarkCommand.GcCounters(5L, 12L), gc.get());
        verify(first).getCollectionCount();
        verify(first).getCollectionTime();
        verify(second).getCollectionCount();
        verify(second).getCollectionTime();

        when(second.getCollectionCount()).thenReturn(-1L);
        assertEquals(new SchedulingBenchmarkCommand.GcCounters(-1L, 12L), gc.get());
        when(second.getCollectionCount()).thenReturn(3L);
        when(second.getCollectionTime()).thenReturn(-1L);
        assertEquals(new SchedulingBenchmarkCommand.GcCounters(5L, -1L), gc.get());
        assertEquals(new SchedulingBenchmarkCommand.GcCounters(-1L, -1L),
            SchedulingBenchmarkCommand.garbageCollectionClock(List.of()).get());
    }
}
