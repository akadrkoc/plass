package com.plass.payment;

/**
 * Published when a refund_requests row was written by a cancellation. {@link RefundListener} tries the
 * refund right after that transaction commits; the row itself is what guarantees the refund happens.
 */
public record RefundRequested(long refundRequestId) {
}
