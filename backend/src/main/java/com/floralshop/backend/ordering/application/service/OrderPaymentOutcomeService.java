package com.floralshop.backend.ordering.application.service;

import java.util.Objects;

import com.floralshop.backend.ordering.application.port.out.OrderRepositoryPort;
import com.floralshop.backend.ordering.domain.exception.OrderStatusConflictException;
import com.floralshop.backend.ordering.domain.model.Order;
import com.floralshop.backend.ordering.domain.model.OrderStatus;

// Qué le pasa al pedido cuando uno de sus pagos se resuelve (ADR 0016, D.10, A.16, A.21 y A.22).
// El criterio común de D.10 vive aquí, junto a los datos del pedido: el aviso, el job y la conciliación lo usan
// igual. La marca no_slot_since solo se interpreta con Order.isPendingWithSlot(), que también usa iniciar un pago
// para no cobrar un pedido inconsistente. Siempre devuelve lo que decidió; nunca cambia nada en silencio.
// Se llama con el pedido YA bloqueado (OrderLockService) dentro de la transacción de quien llama, que es la misma
// en la que se guarda el pago (D.5 y D.7). Java puro, sin anotaciones de Spring.
public class OrderPaymentOutcomeService {

    // Qué pasó con el pedido al aprobarse uno de sus pagos.
    public enum ApprovalOutcome {
        // Pendiente de pago y con su franja: quedó confirmado, y conserva la franja.
        CONFIRMED,
        // Pendiente de pago sin franja (A.2): quedó pagado sin franja; decide la florista (A.3).
        PAID_WITHOUT_SLOT,
        // Ya estaba confirmado o pagado sin franja por otro pago: posible cobro doble (A.22). El pedido no cambia.
        ALREADY_PAID,
        // Ya estaba cancelado: se cobró un pedido cancelado (A.21). El pedido no cambia.
        ORDER_CANCELLED,
        // Pendiente de pago con la marca de "sin franja" anotada: el invariante de D.5 está roto (D.10). No se cambió
        // nada, y quien llama no debe guardar el pago: deshace todo, responde con un error y pide revisión humana.
        SLOT_INCONSISTENT
    }

    // Qué pasó con el pedido al cerrarse uno de sus intentos sin aprobación (EXPIRED o CANCELLED).
    public enum ClosureOutcome {
        // Pendiente de pago sin franja: quedó cancelado (A.16). La franja ya estaba libre.
        CANCELLED,
        // Cualquier otro estado: el pedido no cambia. Por ejemplo, uno pendiente de pago con su franja lo decide el
        // job al vencer la retención (A.12); uno confirmado o pagado sin franja solo ve cerrarse ese pago (A.21).
        UNCHANGED
    }

    private final OrderRepositoryPort orders;

    public OrderPaymentOutcomeService(OrderRepositoryPort orders) {
        this.orders = orders;
    }

    // Un pago del pedido quedó aprobado (D.10, criterio común): decide por la franja, no por la retención.
    // Un pedido pendiente de pago se confirma aunque su retención haya vencido, mientras conserve la franja (P15).
    public ApprovalOutcome applyApproval(Order lockedOrder) {
        Objects.requireNonNull(lockedOrder, "El pedido bloqueado es obligatorio");
        return switch (lockedOrder.status()) {
            case PENDING_PAYMENT -> {
                if (!lockedOrder.isPendingWithSlot()) {
                    yield ApprovalOutcome.SLOT_INCONSISTENT;
                }
                if (!orders.confirmWithSlot(idOf(lockedOrder))) {
                    throw new OrderStatusConflictException(lockedOrder.publicCode(), OrderStatus.PENDING_PAYMENT,
                            OrderStatus.CONFIRMED);
                }
                yield ApprovalOutcome.CONFIRMED;
            }
            case PENDING_PAYMENT_NO_SLOT -> {
                change(lockedOrder, OrderStatus.PAID_WITHOUT_SLOT);
                yield ApprovalOutcome.PAID_WITHOUT_SLOT;
            }
            case CONFIRMED, PAID_WITHOUT_SLOT -> ApprovalOutcome.ALREADY_PAID;
            case CANCELLED -> ApprovalOutcome.ORDER_CANCELLED;
        };
    }

    // Un intento del pedido se cerró sin aprobación, con un resultado definitivo reconocido (A.16 y A.18).
    // Solo un pedido sin franja se cancela aquí; el aviso nunca libera una franja (D.4).
    public ClosureOutcome applyClosure(Order lockedOrder) {
        Objects.requireNonNull(lockedOrder, "El pedido bloqueado es obligatorio");
        if (lockedOrder.status() == OrderStatus.PENDING_PAYMENT_NO_SLOT) {
            change(lockedOrder, OrderStatus.CANCELLED);
            return ClosureOutcome.CANCELLED;
        }
        return ClosureOutcome.UNCHANGED;
    }

    // Cambio condicional (D.8). Si no cambia ninguna fila, el pedido no era el que está en la base: se lanza para
    // que la transacción se deshaga entera, en vez de seguir como si hubiera cambiado.
    private void change(Order lockedOrder, OrderStatus target) {
        OrderStatus from = lockedOrder.status();
        if (!from.canTransitionTo(target)) {
            throw new IllegalStateException("Transición no permitida: " + from + " -> " + target);
        }
        if (!orders.changeStatus(idOf(lockedOrder), from, target)) {
            throw new OrderStatusConflictException(lockedOrder.publicCode(), from, target);
        }
    }

    // Un pedido bloqueado viene de la base: siempre tiene id.
    private static long idOf(Order lockedOrder) {
        return Objects.requireNonNull(lockedOrder.id(), "El pedido bloqueado tiene que venir de la base");
    }
}
