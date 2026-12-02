package com.floralshop.backend.ordering.domain.exception;

import java.time.Duration;

// Otro proceso tenía bloqueado el pedido y no lo soltó dentro de la espera máxima (ADR 0016, D.4). La base ya
// canceló la lectura; quien llama deshace su transacción, no cambia nada y responde que se reintente (el aviso,
// con un 503). El mensaje solo lleva el id interno del pedido y la espera, sin datos personales.
public class OrderLockTimeoutException extends RuntimeException {

    public OrderLockTimeoutException(long orderId, Duration maxWait) {
        super("El pedido " + orderId + " siguió bloqueado por otro proceso después de " + maxWait.toMillis()
                + " ms: no se cambió nada");
    }
}
