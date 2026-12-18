package io.github.jnesew.comicviewer.render;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

public class BufferingPolicyTest {
    private static final long MIB = 1024L * 1024L;

    @Test public void deviceDefaultFollowsFourAndEightGbMemoryClasses() {
        assertEquals(BufferingPolicy.HIGH,
                BufferingPolicy.deviceDefault(7680L * MIB));
        assertEquals(BufferingPolicy.HIGH,
                BufferingPolicy.deviceDefault(12L * 1024L * MIB));
        assertEquals(BufferingPolicy.HIGH,
                BufferingPolicy.deviceDefault(8L * 1024L * MIB));
        assertEquals(BufferingPolicy.HIGH, BufferingPolicy.deviceDefault(6800L * MIB));
        assertEquals(BufferingPolicy.INCREASED, BufferingPolicy.deviceDefault(6800L * MIB - 1));
        assertEquals(BufferingPolicy.INCREASED,
                BufferingPolicy.deviceDefault(6L * 1024L * MIB));
        assertEquals(BufferingPolicy.INCREASED,
                BufferingPolicy.deviceDefault(4L * 1024L * MIB));
        assertEquals(BufferingPolicy.INCREASED, BufferingPolicy.deviceDefault(3400L * MIB));
        assertEquals(BufferingPolicy.STANDARD, BufferingPolicy.deviceDefault(3400L * MIB - 1));
        assertEquals(BufferingPolicy.STANDARD,
                BufferingPolicy.deviceDefault(3L * 1024L * MIB));
        assertEquals(BufferingPolicy.STANDARD, BufferingPolicy.deviceDefault(0));
        assertEquals(BufferingPolicy.STANDARD, BufferingPolicy.deviceDefault(-1));
    }

    @Test public void explicitChoicesSurviveDefaultChangesAndAutoCanBeRestored() {
        assertEquals(BufferingPolicy.HIGH,
                BufferingPolicy.resolvePreference(null, BufferingPolicy.HIGH));
        assertEquals(BufferingPolicy.INCREASED,
                BufferingPolicy.resolvePreference(null, BufferingPolicy.INCREASED));
        assertEquals(BufferingPolicy.STANDARD,
                BufferingPolicy.resolvePreference(null, BufferingPolicy.STANDARD));
        for (String choice : new String[]{BufferingPolicy.STANDARD, BufferingPolicy.INCREASED,
                BufferingPolicy.HIGH}) {
            assertEquals(choice, BufferingPolicy.resolvePreference(choice, BufferingPolicy.HIGH));
            assertEquals(choice, BufferingPolicy.resolvePreference(choice, BufferingPolicy.INCREASED));
            assertEquals(choice, BufferingPolicy.resolvePreference(choice, BufferingPolicy.STANDARD));
        }
        assertEquals(BufferingPolicy.HIGH, BufferingPolicy.resolvePreference(
                BufferingPolicy.DEVICE_DEFAULT, BufferingPolicy.HIGH));
        assertEquals(BufferingPolicy.INCREASED, BufferingPolicy.resolvePreference(
                BufferingPolicy.DEVICE_DEFAULT, BufferingPolicy.INCREASED));
        assertEquals(BufferingPolicy.DEVICE_DEFAULT, BufferingPolicy.preferenceChoice("invalid"));
    }

    @Test public void nativeAndSystemPressureBlockWorkEvenWithAmpleJavaHeap() {
        assertTrue(memoryRoom(220, 64, 2048, false, false));
        assertFalse(memoryRoom(220, 400, 2048, false, false));
        assertFalse(memoryRoom(220, 64, 500, false, false));
        assertFalse(memoryRoom(220, 64, 2048, true, false));
        assertFalse(memoryRoom(220, 64, 2048, false, true));
        assertFalse(memoryRoom(15, 64, 2048, false, false));
        assertFalse(BufferingPolicy.hasMemoryRoom(256L * MIB, 220L * MIB,
                64L * MIB, 0L, 2048L * MIB, 200L * MIB, false, false));
    }

    @Test public void optionalHeadroomPreservesNativeSystemAndHeapReserves() {
        long heap = 256 * MIB, system = 8192 * MIB;
        // 36 MiB Java, 40 MiB decode reserve, leaving 180 MiB for native allocations.
        assertEquals(2 * MIB, BufferingPolicy.headroomBytes(heap, 220 * MIB, 178 * MIB,
                system, 2048 * MIB, 200 * MIB, false, false));
        assertEquals(-MIB, BufferingPolicy.headroomBytes(heap, 220 * MIB, 181 * MIB,
                system, 2048 * MIB, 200 * MIB, false, false));
        long minimum = 200 * MIB + system / 20;
        assertEquals(1, BufferingPolicy.headroomBytes(heap, 220 * MIB, 0,
                system, minimum + 1, 200 * MIB, false, false));
        assertEquals(BufferingPolicy.PRESSURE, BufferingPolicy.headroomBytes(heap, 220 * MIB, 0,
                system, minimum - 1, 200 * MIB, false, false));
        assertEquals(BufferingPolicy.PRESSURE, BufferingPolicy.headroomBytes(heap, 15 * MIB, 0,
                system, 2048 * MIB, 200 * MIB, false, false));
    }

    private static boolean memoryRoom(long javaFree, long nativeUsed, long systemFree,
            boolean lowMemory, boolean lowRam) {
        return BufferingPolicy.hasMemoryRoom(256L * MIB, javaFree * MIB, nativeUsed * MIB,
                8192L * MIB, systemFree * MIB, 200L * MIB, lowMemory, lowRam);
    }

    @Test public void standardRetainsCurrentVisibleLimitWithoutOffscreenWork() {
        assertEquals(BufferingPolicy.STANDARD, BufferingPolicy.normalize("unknown"));
        assertEquals(0, BufferingPolicy.lookaheadViewports(BufferingPolicy.STANDARD));
        assertEquals(0, BufferingPolicy.queuedTiles(BufferingPolicy.STANDARD));
        assertEquals(0L, BufferingPolicy.speculativeBytes(BufferingPolicy.STANDARD, 512L * MIB));
        assertEquals(64L * MIB, BufferingPolicy.backingBytesPerDocument(512L * MIB));
        assertEquals(24L * MIB, BufferingPolicy.backingBytesPerDocument(128L * MIB));
    }

    @Test public void extraTilesFitSharedHeadroomAcrossThreeIssues() {
        assertEquals(0L, BufferingPolicy.speculativeBytes(BufferingPolicy.HIGH, 128L * MIB));
        for (long heap : new long[]{192L * MIB, 256L * MIB, 512L * MIB, 1024L * MIB}) {
            long visible = 3L * BufferingPolicy.backingBytesPerDocument(heap);
            long standard = BufferingPolicy.speculativeBytes(BufferingPolicy.STANDARD, heap);
            long increased = BufferingPolicy.speculativeBytes(BufferingPolicy.INCREASED, heap);
            long high = BufferingPolicy.speculativeBytes(BufferingPolicy.HIGH, heap);
            assertTrue(standard <= increased && increased <= high);
            assertTrue(visible + high + Math.max(16L * MIB, heap / 10L)
                    <= Math.max(visible + Math.max(16L * MIB, heap / 10L), heap * 3L / 5L));
        }
    }

    @Test public void optionalLevelsUseTheirConfiguredLookahead() {
        assertEquals(1, BufferingPolicy.lookaheadViewports(BufferingPolicy.INCREASED));
        assertEquals(3, BufferingPolicy.lookaheadViewports(BufferingPolicy.HIGH));
    }
}
