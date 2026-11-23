package com.floralshop.backend.payment.domain.exception;

import java.time.Duration;

// Otro proceso tenía bloqueado el pago y no lo soltó dentro de la espera máxima (ADR 0016, D.4). La base ya
// canceló la lectura; quien llama deshace su transacción, no cambia nada y responde que se reintente (el aviso,
// con un 503). El mensaje solo lleva el id del pago y la espera.
public class PaymentLockTimeoutException extends RuntimeException {

    public PaymentLockTimeoutException(long paymentId, Duration maxWait) {
        super("El pago " + paymentId + " siguió bloqueado por otro proceso después de " + maxWait.toMillis()
                + " ms: no se cambió nada");
    }
}
