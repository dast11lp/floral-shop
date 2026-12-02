package com.floralshop.backend.ordering.domain.exception;

import java.util.UUID;

// No hay un pedido con ese código público, o con ese id interno.
public class OrderNotFoundException extends RuntimeException {

    public OrderNotFoundException(UUID publicCode) {
        super("No existe el pedido " + publicCode);
    }

    // Por id interno: lo usan otros módulos que guardan el id del pedido como dato (por ejemplo, un pago), sin clave
    // foránea (ADR 0013, punto 2).
    public OrderNotFoundException(long orderId) {
        super("No existe el pedido con id " + orderId);
    }
}
