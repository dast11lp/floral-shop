package com.floralshop.backend.ordering.application.service;

import java.time.Duration;
import java.util.UUID;

import com.floralshop.backend.ordering.application.port.out.OrderRepositoryPort;
import com.floralshop.backend.ordering.domain.exception.OrderNotFoundException;
import com.floralshop.backend.ordering.domain.model.Order;

// El candado del pedido para otros módulos (por ejemplo, pagos): SELECT ... FOR UPDATE (ADR 0016, D.7).
// Mientras dure la transacción de quien lo pide, nadie más puede cambiar ese pedido; quien llegue después
// espera su turno y lee lo que dejó el primero. Java puro, sin anotaciones de Spring.
public class OrderLockService {

    private final OrderRepositoryPort orders;

    public OrderLockService(OrderRepositoryPort orders) {
        this.orders = orders;
    }

    // Tiene que ser la PRIMERA lectura del pedido dentro de la transacción: si antes se leyó sin candado,
    // Hibernate devuelve la copia que ya tenía, con datos viejos (ADR 0016, "Cuidado con Hibernate").
    // Sin una transacción abierta falla: un candado que se suelta al instante no protege nada.
    public Order lockByPublicCode(UUID publicCode) {
        return orders.findByPublicCodeForUpdate(publicCode).orElseThrow(() -> new OrderNotFoundException(publicCode));
    }

    // El mismo candado, por el id interno (el que guarda un pago), con una espera máxima (ADR 0016, D.4): lo usa
    // quien resuelve un pago con lo que informa la pasarela (el aviso y, más adelante, la conciliación), que no
    // puede esperar sin límite. Sin transacción falla. A diferencia de lockByPublicCode, no hace falta que sea la
    // primera lectura del pedido: después de bloquear vuelve a leerlo de la base (reforzado el 2026-11-22). maxWait tiene que ser de al menos 1 ms (lo revisa el adaptador: en JPA,
    // 0 significa "no esperar"). Si la espera se agota, sale OrderLockTimeoutException y quien llama deshace su
    // transacción.
    public Order lockById(long orderId, Duration maxWait) {
        return orders.findByIdForUpdate(orderId, maxWait).orElseThrow(() -> new OrderNotFoundException(orderId));
    }
}
