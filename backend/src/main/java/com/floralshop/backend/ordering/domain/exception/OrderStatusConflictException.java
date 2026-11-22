package com.floralshop.backend.ordering.domain.exception;

import java.util.UUID;

import com.floralshop.backend.ordering.domain.model.OrderStatus;

// Se decidió cambiar el estado de un pedido bloqueado, pero la actualización condicional no cambió ninguna fila
// (ADR 0016, D.8): el pedido que se pasó no era el que está en la base. Con el bloqueo puesto no debería pasar;
// si pasa, la transacción se deshace entera (el pago tampoco cambia) y quien llama responde con un error para
// reintentar. El mensaje no lleva datos personales: solo el código público del pedido y los estados.
public class OrderStatusConflictException extends RuntimeException {

    public OrderStatusConflictException(UUID publicCode, OrderStatus expected, OrderStatus target) {
        super("El pedido " + publicCode + " no estaba en " + expected + " al pasarlo a " + target
                + ": no se cambió nada");
    }
}
