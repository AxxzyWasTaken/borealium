package org.aurora.borealium.uma;

import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UmaCopyCoalescerTest {

    @Test
    void mergesColinearAdjacentRangesWithoutRepack() {
        Object buf = new Object();
        List<UmaCopyCoalescer.CopySpec> input = List.of(
                new UmaCopyCoalescer.CopySpec(buf, 0L, 4096L, 512L, 0),
                new UmaCopyCoalescer.CopySpec(buf, 512L, 4608L, 1024L, 1),
                new UmaCopyCoalescer.CopySpec(buf, 1536L, 5632L, 256L, 2)
        );

        UmaCopyCoalescer.Result result = UmaCopyCoalescer.coalesce(input, 0L);

        assertEquals(3, result.inputCount());
        assertEquals(1, result.outputCount());
        assertEquals(2, result.copiesSaved());

        UmaCopyCoalescer.CoalescedCopy cmd = result.commands().get(0);
        assertFalse(cmd.repacked(), "Co-linear adjacent copies must merge in metadata only");
        assertEquals(0L, cmd.readOffset());
        assertEquals(4096L, cmd.writeOffset());
        assertEquals(1792L, cmd.bytes());
    }

    @Test
    void coalescesDescendingUnsortedArenaAllocationsWithRepack() {
        Object buf = new Object();
        // Mirrors BufferArena.alloc descending writeOffsets paired with ascending staging readOffsets.
        List<UmaCopyCoalescer.CopySpec> input = List.of(
                new UmaCopyCoalescer.CopySpec(buf, 0L, 1024L, 512L, 0),
                new UmaCopyCoalescer.CopySpec(buf, 512L, 512L, 512L, 1),
                new UmaCopyCoalescer.CopySpec(buf, 1024L, 0L, 512L, 2)
        );

        long mem = MemoryUtil.nmemCalloc(1, 4096L);
        try {
            for (int i = 0; i < 512; i++) {
                MemoryUtil.memPutByte(mem + i, (byte) 0xAA);
                MemoryUtil.memPutByte(mem + 512 + i, (byte) 0xBB);
                MemoryUtil.memPutByte(mem + 1024 + i, (byte) 0xCC);
            }

            UmaCopyCoalescer.Result result = UmaCopyCoalescer.coalesce(input, 0L);
            assertEquals(1, result.outputCount());
            assertEquals(2, result.copiesSaved());

            UmaCopyCoalescer.CoalescedCopy copy = result.commands().get(0);
            assertTrue(copy.repacked());
            assertEquals(0L, copy.writeOffset());
            assertEquals(1536L, copy.bytes());

            UmaCopyCoalescer.materializeRepack(mem, copy);
            long outBase = mem + copy.readOffset();
            for (int i = 0; i < 512; i++) {
                assertEquals((byte) 0xCC, MemoryUtil.memGetByte(outBase + i));
                assertEquals((byte) 0xBB, MemoryUtil.memGetByte(outBase + 512 + i));
                assertEquals((byte) 0xAA, MemoryUtil.memGetByte(outBase + 1024 + i));
            }
        } finally {
            MemoryUtil.nmemFree(mem);
        }
    }

    @Test
    void overlappingCommandsPreserveLatestSequenceData() {
        Object buf = new Object();
        // seq 0 writes [100..200) with 0x11, seq 1 writes [120..180) with 0x22,
        // seq 2 writes [50..130) with 0x33 -> combined span [50..200) = 150 bytes:
        // [50..130) = 0x33, [130..180) = 0x22, [180..200) = 0x11.
        List<UmaCopyCoalescer.CopySpec> input = List.of(
                new UmaCopyCoalescer.CopySpec(buf, 0L, 100L, 100L, 0),
                new UmaCopyCoalescer.CopySpec(buf, 100L, 120L, 60L, 1),
                new UmaCopyCoalescer.CopySpec(buf, 200L, 50L, 80L, 2)
        );

        long mem = MemoryUtil.nmemCalloc(1, 2048L);
        try {
            MemoryUtil.memSet(mem, 0x11, 100L);
            MemoryUtil.memSet(mem + 100L, 0x22, 60L);
            MemoryUtil.memSet(mem + 200L, 0x33, 80L);

            UmaCopyCoalescer.Result result = UmaCopyCoalescer.coalesce(input, 0L);
            assertEquals(1, result.outputCount());
            UmaCopyCoalescer.CoalescedCopy copy = result.commands().get(0);
            assertEquals(50L, copy.writeOffset());
            assertEquals(150L, copy.bytes());
            assertTrue(copy.repacked());

            UmaCopyCoalescer.materializeRepack(mem, copy);
            long base = mem + copy.readOffset();
            for (int off = 0; off < 150; off++) {
                byte expected;
                if (off < 80) {
                    expected = 0x33; // [50..130)
                } else if (off < 130) {
                    expected = 0x22; // [130..180)
                } else {
                    expected = 0x11; // [180..200)
                }
                assertEquals(expected, MemoryUtil.memGetByte(base + off), "Mismatch at offset " + off);
            }
        } finally {
            MemoryUtil.nmemFree(mem);
        }
    }

    @Test
    void prunesCompletelyShadowedCommandsWithoutRepacking() {
        Object buf = new Object();
        List<UmaCopyCoalescer.CopySpec> input = List.of(
                new UmaCopyCoalescer.CopySpec(buf, 0L, 256L, 64L, 0),
                new UmaCopyCoalescer.CopySpec(buf, 512L, 200L, 256L, 1)
        );

        UmaCopyCoalescer.Result result = UmaCopyCoalescer.coalesce(input, 0L);
        assertEquals(1, result.outputCount());
        assertEquals(1, result.copiesSaved());
        UmaCopyCoalescer.CoalescedCopy copy = result.commands().get(0);
        assertFalse(copy.repacked());
        assertEquals(512L, copy.readOffset());
        assertEquals(200L, copy.writeOffset());
        assertEquals(256L, copy.bytes());
    }

    @Test
    void isolatesMultipleDestinationBuffers() {
        Object bufA = new Object();
        Object bufB = new Object();

        List<UmaCopyCoalescer.CopySpec> input = List.of(
                new UmaCopyCoalescer.CopySpec(bufA, 0L, 0L, 256L, 0),
                new UmaCopyCoalescer.CopySpec(bufB, 256L, 256L, 256L, 1),
                new UmaCopyCoalescer.CopySpec(bufA, 512L, 256L, 256L, 2),
                new UmaCopyCoalescer.CopySpec(bufB, 768L, 512L, 256L, 3)
        );

        UmaCopyCoalescer.Result result = UmaCopyCoalescer.coalesce(input, 0L);
        assertEquals(2, result.outputCount());
        assertEquals(2, result.copiesSaved());
        assertTrue(result.commands().get(0).buffer() == bufA);
        assertEquals(512L, result.commands().get(0).bytes());
        assertTrue(result.commands().get(1).buffer() == bufB);
        assertEquals(512L, result.commands().get(1).bytes());
    }

    @Test
    void respectsMaxGapBoundaryAndZeroFillsBridgedGap() {
        Object buf = new Object();
        // Gap of 64 bytes between [0..128) and [192..320); second gap of 128 bytes before [448..512).
        List<UmaCopyCoalescer.CopySpec> input = List.of(
                new UmaCopyCoalescer.CopySpec(buf, 0L, 0L, 128L, 0),
                new UmaCopyCoalescer.CopySpec(buf, 128L, 192L, 128L, 1),
                new UmaCopyCoalescer.CopySpec(buf, 256L, 448L, 64L, 2)
        );

        // With maxGap = 0, nothing merges.
        UmaCopyCoalescer.Result noGap = UmaCopyCoalescer.coalesce(input, 0L);
        assertEquals(3, noGap.outputCount());
        assertEquals(0, noGap.copiesSaved());

        // With maxGap = 64, first two merge ([0..320)), third stays separate ([448..512)).
        long mem = MemoryUtil.nmemCalloc(1, 2048L);
        try {
            MemoryUtil.memSet(mem, 0x5A, 128L);
            MemoryUtil.memSet(mem + 128L, 0x7E, 128L);
            MemoryUtil.memSet(mem + 256L, 0x42, 64L);
            // Poison scratch region with non-zero bytes to prove zero-fill occurs in the bridged gap.
            MemoryUtil.memSet(mem + 512L, 0xFF, 512L);

            final long[] scratch = {512L};
            UmaCopyCoalescer.Result withGap = UmaCopyCoalescer.coalesce(
                    input, 64L, 1024L * 1024L, 1024L * 1024L, n -> {
                        long o = scratch[0];
                        scratch[0] += n;
                        return o;
                    }
            );
            assertEquals(2, withGap.outputCount());
            assertEquals(1, withGap.copiesSaved());

            UmaCopyCoalescer.CoalescedCopy firstMerged = withGap.commands().get(0);
            assertTrue(firstMerged.repacked());
            assertEquals(320L, firstMerged.bytes());

            UmaCopyCoalescer.materializeRepack(mem, firstMerged);
            long base = mem + firstMerged.readOffset();
            for (int i = 0; i < 128; i++) assertEquals((byte) 0x5A, MemoryUtil.memGetByte(base + i));
            for (int i = 128; i < 192; i++) assertEquals((byte) 0x00, MemoryUtil.memGetByte(base + i));
            for (int i = 192; i < 320; i++) assertEquals((byte) 0x7E, MemoryUtil.memGetByte(base + i));
        } finally {
            MemoryUtil.nmemFree(mem);
        }
    }

    @Test
    void fallsBackSafelyInSequenceOrderWhenAllocatorRejects() {
        Object buf = new Object();
        List<UmaCopyCoalescer.CopySpec> input = List.of(
                new UmaCopyCoalescer.CopySpec(buf, 0L, 100L, 100L, 0),
                new UmaCopyCoalescer.CopySpec(buf, 100L, 120L, 60L, 1)
        );

        UmaCopyCoalescer.Result result = UmaCopyCoalescer.coalesce(
                input, 0L, 1024L * 1024L, 1024L * 1024L, bytes -> -1L
        );
        assertEquals(2, result.outputCount());
        assertEquals(100L, result.commands().get(0).writeOffset());
        assertEquals(120L, result.commands().get(1).writeOffset());
        assertFalse(result.commands().get(0).repacked());
        assertFalse(result.commands().get(1).repacked());
    }
}
