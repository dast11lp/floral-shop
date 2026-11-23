package com.floralshop.backend.ordering.application.port.out;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import com.floralshop.backend.ordering.domain.model.Order;
import com.floralshop.backend.ordering.domain.model.OrderStatus;

// Puerto de salida: guardar y buscar pedidos.
public interface OrderRepositoryPort {

    // Guarda el pedido con sus líneas y devuelve la versión guardada (con id).
    Order save(Order order);

    Optional<Order> findByPublicCode(UUID publicCode);

    // El pedido por su id interno, sin candado. Para leerlo fuera de una transacción que lo bloquee (por ejemplo,
    // el código público para un error operativo de pagos, ADR 0016, F, tanda 5).
    Optional<Order> findById(long orderId);

    // El pedido con candado (SELECT ... FOR UPDATE) hasta que termine la transacción de quien lo pide.
    // Exige una transacción abierta (ADR 0016, D.7).
    Optional<Order> findByPublicCodeForUpdate(UUID publicCode);

    // El pedido con candado, por su id, esperando como máximo maxWait (de 1 ms en adelante) si otro proceso lo tiene
    // (ADR 0016, D.4 y D.7). Exige una transacción abierta. Devuelve el estado actual de la base, aunque el pedido ya
    // se hubiera leído antes en la misma transacción ("Cuidado con Hibernate", ADR 0016, F). Si la espera se agota, lanza OrderLockTimeoutException,
    // y la transacción de quien llama tiene que deshacerse.
    Optional<Order> findByIdForUpdate(long orderId, Duration maxWait);

    // Mueve el vencimiento de la franja de un pedido pendiente de pago, sin pasar de su tope.
    // Devuelve false si el pedido ya no está pendiente o si la fecha pasa del tope.
    boolean updateHold(long orderId, Instant holdExpiresAt);

    // PENDING_PAYMENT → CONFIRMED, solo si el pedido sigue pendiente de pago y conserva su franja (no_slot_since
    // vacío, ADR 0016, D.10). Actualización condicional de una fila (D.8) que exige una transacción abierta con el
    // pedido bloqueado (D.7). Solo cambia el estado. Devuelve false si no cambió ninguna fila.
    boolean confirmWithSlot(long orderId);

    // De un estado esperado a otro, solo si el pedido sigue en "from" (D.8). Exige una transacción abierta con el
    // pedido bloqueado (D.7). Solo cambia el estado: no_slot_since, la retención y la franja no se tocan.
    // Quién puede pasar de qué estado a cuál lo decide el servicio (OrderStatus.canTransitionTo).
    // Devuelve false si no cambió ninguna fila.
    boolean changeStatus(long orderId, OrderStatus from, OrderStatus to);
}