package io.tvboxturbo;

public class SegmentIntegrityTest {
    public static void main(String[] args) {
        assert SegmentIntegrity.isMultipartContentType("multipart/byteranges; boundary=x");
        assert !SegmentIntegrity.isMultipartContentType("video/mp2t");

        assert SegmentIntegrity.parseContentRange(null) == null;
        assert SegmentIntegrity.parseContentRange("items 0-10/20") == null;
        assert SegmentIntegrity.parseContentRange("bytes 10-5/20") == null;
        assert SegmentIntegrity.parseContentRange("bytes 0-20/20") == null;

        SegmentIntegrity.RangeInfo unk = SegmentIntegrity.parseContentRange("bytes 0-32767/*");
        assert unk != null && unk.total == -1L;
        assert !SegmentIntegrity.isValidPartialResponse(unk, 0L, false, 32768L, -1L);

        SegmentIntegrity.RangeInfo full = SegmentIntegrity.parseContentRange("bytes 0-65535/65536");
        assert SegmentIntegrity.isValidPartialResponse(full, 0L, false, 65536L, -1L);
        assert !SegmentIntegrity.isValidPartialResponse(full, 0L, false, 32768L, -1L);
        assert !SegmentIntegrity.isValidPartialResponse(full, 0L, false, 65536L, 100000L);

        SegmentIntegrity.RangeInfo tail = SegmentIntegrity.parseContentRange("bytes 16384-65535/65536");
        assert !SegmentIntegrity.isValidPartialResponse(tail, 0L, false, 49152L, 65536L);
        assert SegmentIntegrity.isValidPartialResponse(tail, 16384L, true, 49152L, 65536L);
        assert !SegmentIntegrity.isValidPartialResponse(tail, 1000L, true, 49152L, 65536L);
        // Range ending before requested startOff (stale prefix, e.g. 0-9/100 for startOff=50) must be rejected.
        SegmentIntegrity.RangeInfo stalePrefix = SegmentIntegrity.parseContentRange("bytes 0-9/100");
        assert !SegmentIntegrity.isValidPartialResponse(stalePrefix, 50L, true, 10L, 100L);

        // HedgeBudget: max 3 regular, max 1 emergency, max 4 total per rolling 30s.
        SegmentIntegrity.HedgeBudget b = new SegmentIntegrity.HedgeBudget(30000L, 3, 1, 1024L * 1024L);
        assert b.tryAcquire(1000L, 200000.0, true);
        assert !b.tryAcquire(1500L, 200000.0, true);
        assert b.tryAcquire(2000L, 200000.0, false);
        assert b.tryAcquire(3000L, 200000.0, false);
        assert b.tryAcquire(4000L, 200000.0, false);
        assert !b.tryAcquire(5000L, 200000.0, false);
        // Rolling expiry frees oldest emergency slot after 30s.
        assert b.tryAcquire(31001L, 200000.0, true);

        // Atomic reserve/settle byte budget: 1 byte left blocks concurrent second reservation.
        SegmentIntegrity.HedgeBudget bb = new SegmentIntegrity.HedgeBudget(30000L, 3, 1, 100L);
        long maxB = bb.maxBudgetBytes(1000.0);
        bb.settleBytes(1000L, 0L, maxB - 1L);
        assert bb.remainingBytes(1000L, 1000.0) == 1L;
        long g1 = bb.reserveBytes(1000L, 1000.0, 32768);
        assert g1 == 1L;
        assert bb.reserveBytes(1000L, 1000.0, 32768) == 0L;
        // Refund on EOF / error restores budget cleanly.
        bb.settleBytes(1000L, g1, 0L);
        assert bb.remainingBytes(1000L, 1000.0) == 1L && bb.getReservedBytes() == 0L;
        // Actual read consumes final byte permanently within window.
        long g2 = bb.reserveBytes(1000L, 1000.0, 32768);
        bb.settleBytes(1000L, g2, 1L);
        assert bb.remainingBytes(1000L, 1000.0) == 0L && bb.getReservedBytes() == 0L;

        System.out.println("SegmentIntegrityTest passed");
    }
}
