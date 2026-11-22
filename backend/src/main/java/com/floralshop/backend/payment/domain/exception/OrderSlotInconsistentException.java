package com.floralshop.backend.payment.domain.exception;

import java.util.UUID;

// El pedido está pendiente de pago pero tiene anotada la marca de "sin franja" (no_slot_since): su franja ya se
// liberó sin que el pedido cambiara de estado. El invariante de D.5 está roto (ADR 0016, D.10). Solo pasa por un
// error de código o un cambio manual en la base.
// No se inicia un pago: si el cliente pagara, la aprobación no podría confirmar el pedido (D.10).
// Para el cliente es lo mismo que un pedido que no se puede pagar (hereda el mensaje y el 409); además, quien
// traduce el error a HTTP escribe un error operativo para que una persona lo revise. Sin datos personales.
public class OrderSlotInconsistentException extends OrderNotPayableException {

    private final UUID orderCode;

    public OrderSlotInconsistentException(UUID orderCode) {
        super(orderCode);
        this.orderCode = orderCode;
    }

    public UUID orderCode() {
        return orderCode;
    }
}
