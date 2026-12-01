package com.surprising.aeron.service.order;

import com.surprising.aeron.protocol.PlaceOrderCommand;

public record ReplaceOrderCheck(long userId, long originalOrderId, long originalOrderRevision,
                                 long userRevision, PlaceOrderCommand command,
                                 ResolvedPlaceOrder resolved,
                                 long requiredReservationUnits) {
    public ReplaceOrderCheck {
        if (userId <= 0 || originalOrderId <= 0 || originalOrderRevision < 0 || userRevision < 0
                || command == null || resolved == null
                || requiredReservationUnits < 0 || command.orderId() != resolved.orderId()) {
            throw new IllegalArgumentException("invalid resolved matching admission");
        }
    }
}
