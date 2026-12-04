package com.plass.payment;

/** Why a refund_requests row exists. Stored as text in refund_requests.source. */
public enum RefundSource {
    USER_CANCEL,
    EVENT_CANCEL,
    PAY_NOT_COMMITTED
}
