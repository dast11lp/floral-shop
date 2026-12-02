package com.floralshop.backend.payment.application.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

import com.floralshop.backend.ordering.application.service.OrderLockService;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ApprovalOutcome;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ClosureOutcome;
import com.floralshop.backend.ordering.domain.model.Order;
import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.GatewayStatus.Outcome;
import com.floralshop.backend.payment.application.port.out.PaymentRepositoryPort;
import com.floralshop.backend.payment.application.service.PaymentResolution.OtherAttempt;
import com.floralshop.backend.payment.domain.model.Payment;
import com.floralshop.backend.payment.domain.model.PaymentStatus;

// La transacción corta que resuelve un pago con lo que ya informó la pasarela (ADR 0016, D.4, paso 5, y la tabla de
// decisión; F, "El paso 3", tanda 4). Su transacción la declara infra/config (TransactionalPaymentResolutionService).
// - No consulta a la pasarela ni escribe errores operativos: eso lo hace el coordinador, fuera de la transacción.
//   Aquí solo se bloquea, se decide y se guarda; lo decidido sale en un PaymentResolution.
// - Bloquea el pedido y DESPUÉS el pago (D.7), cada uno con su espera máxima (D.4). Los dos bloqueos vuelven a leer
//   la fila, así que se decide con el estado actual aunque otro proceso lo haya cambiado mientras se esperaba.
// - Los cambios son condicionales (D.8). Con los dos bloqueos puestos nadie más puede cambiarlos: si uno no cambia
//   ninguna fila, se lanza un error y la transacción se deshace entera, en vez de seguir como si hubiera cambiado.
// - Si una espera se agota, sale OrderLockTimeoutException o PaymentLockTimeoutException y no se guarda nada.
// Java puro, sin anotaciones de Spring.
public class PaymentResolutionService {

    private final OrderLockService orderLocks;
    private final OrderPaymentOutcomeService orderOutcomes;
    private final PaymentRepositoryPort payments;
    private final Clock clock;
    private final Duration lockTimeout;

    public PaymentResolutionService(OrderLockService orderLocks, OrderPaymentOutcomeService orderOutcomes,
                                    PaymentRepositoryPort payments, Clock clock, Duration lockTimeout) {
        this.orderLocks = Objects.requireNonNull(orderLocks);
        this.orderOutcomes = Objects.requireNonNull(orderOutcomes);
        this.payments = Objects.requireNonNull(payments);
        this.clock = Objects.requireNonNull(clock);
        this.lockTimeout = Objects.requireNonNull(lockTimeout);
    }

    // paymentId y orderId son los del pago que el coordinador encontró por la referencia del cobro. El pedido de un
    // pago nunca cambia, así que se puede bloquear el pedido antes de bloquear el pago.
    // Un resultado UNRECOGNIZED no llega aquí: el coordinador no abre la transacción con él (D.4). Si llega, es un
    // error de programación y falla antes de bloquear nada.
    public PaymentResolution resolve(long paymentId, long orderId, GatewayStatus status) {
        Objects.requireNonNull(status, "Lo que respondió la pasarela es obligatorio");
        if (status.outcome() == Outcome.UNRECOGNIZED) {
            throw new IllegalArgumentException("Un resultado no reconocido no se procesa en una transacción (D.4)");
        }

        Order order = orderLocks.lockById(orderId, lockTimeout);
        Payment payment = payments.findByIdForUpdate(paymentId, lockTimeout)
                .orElseThrow(() -> new IllegalStateException("No existe el pago " + paymentId));
        if (payment.orderId() != orderId) {
            throw new IllegalStateException("El pago " + paymentId + " no es del pedido " + orderId);
        }

        Decision decision = decide(order, payment, status);
        return new PaymentResolution(order.publicCode(), paymentId, payment.providerReference(), payment.status(),
                decision.after, status, decision.approval, decision.closure, decision.unexpected,
                decision.otherAttempt);
    }

    // La tabla de decisión de D.4, fila por fila.
    private Decision decide(Order order, Payment payment, GatewayStatus status) {
        PaymentStatus current = payment.status();
        Outcome outcome = status.outcome();
        return switch (current) {
            case PENDING -> switch (outcome) {
                case APPROVED -> approve(order, payment, status);
                case EXPIRED, CANCELLED -> close(order, payment, status);
                case UNCHANGED -> {
                    requireChanged(payments.recordProviderStatusIfPending(payment.id(), status), payment);
                    yield Decision.nothing(current);
                }
                // Provisional hasta P9: un reembolso de un pago pendiente no cambia nada.
                case REFUNDED -> Decision.unexpected(current);
                case UNRECOGNIZED -> throw new IllegalStateException("Ya se descartó antes de bloquear");
            };
            // A.21: un intento cerrado que la pasarela aprobó después. Un FAILED sin referencia nunca creó el cobro,
            // así que nadie pudo pagarlo: nada.
            case EXPIRED, CANCELLED, FAILED -> outcome == Outcome.APPROVED && payment.providerReference() != null
                    ? approve(order, payment, status)
                    : Decision.nothing(current);
            case PAID -> switch (outcome) {
                // A.4: el pedido no cambia.
                case REFUNDED -> {
                    requireChanged(payments.markRefundedIfPaid(payment.id(), status), payment);
                    yield Decision.changedTo(PaymentStatus.REFUNDED);
                }
                // Un aviso repetido, o uno sin novedad.
                case APPROVED, UNCHANGED -> Decision.nothing(current);
                // Una order aprobada no debería pasar a cerrada.
                case EXPIRED, CANCELLED -> Decision.unexpected(current);
                case UNRECOGNIZED -> throw new IllegalStateException("Ya se descartó antes de bloquear");
            };
            case REFUNDED -> Decision.nothing(current);
        };
    }

    // A PAID desde PENDING o desde un intento cerrado (A.21). Primero se le pregunta al pedido (D.10): si está
    // inconsistente no cambia nada, así que tampoco se guarda el pago y no hay nada que deshacer.
    // resolved_at es la hora en que se procesa la aprobación (decisión del 2026-11-22): la pasarela no la informa.
    private Decision approve(Order order, Payment payment, GatewayStatus status) {
        ApprovalOutcome approval = orderOutcomes.applyApproval(order);
        if (approval == ApprovalOutcome.SLOT_INCONSISTENT) {
            return new Decision(payment.status(), approval, null, false, Optional.empty());
        }
        Instant now = clock.instant();
        requireChanged(payments.markPaidIf(payment.id(), payment.status(), status, now), payment);
        // Solo puede haber un PENDING por pedido (índice único): si queda uno, es otro intento (A.21). Se devuelve con
        // cualquier resultado del pedido, también si ya estaba pagado o cancelado (decisión del 2026-11-23, opción B).
        Optional<OtherAttempt> other = payments.findPendingByOrderId(payment.orderId())
                .map(pending -> new OtherAttempt(pending.id(), pending.provider(), pending.providerReference()));
        return new Decision(PaymentStatus.PAID, approval, null, false, other);
    }

    // PENDING → EXPIRED o CANCELLED, y el pedido según A.16. El aviso nunca libera una franja.
    private Decision close(Order order, Payment payment, GatewayStatus status) {
        requireChanged(payments.closeIfPending(payment.id(), status, clock.instant()), payment);
        ClosureOutcome closure = orderOutcomes.applyClosure(order);
        PaymentStatus after = status.outcome() == Outcome.EXPIRED ? PaymentStatus.EXPIRED : PaymentStatus.CANCELLED;
        return new Decision(after, null, closure, false, Optional.empty());
    }

    // Con el pago bloqueado, un cambio condicional que no toca ninguna fila es un error: se deshace todo, también lo que
    // ya se cambió del pedido. Puede ser un estado distinto del esperado o, al aprobar, un pago sin referencia (la
    // sentencia la exige).
    private static void requireChanged(boolean changed, Payment payment) {
        if (!changed) {
            throw new IllegalStateException("El pago " + payment.id() + " no cambió desde " + payment.status()
                    + " con el bloqueo puesto (otro estado en la base, o falta la referencia): se deshace todo");
        }
    }

    private record Decision(PaymentStatus after, ApprovalOutcome approval, ClosureOutcome closure,
                            boolean unexpected, Optional<OtherAttempt> otherAttempt) {

        static Decision nothing(PaymentStatus current) {
            return new Decision(current, null, null, false, Optional.empty());
        }

        static Decision unexpected(PaymentStatus current) {
            return new Decision(current, null, null, true, Optional.empty());
        }

        static Decision changedTo(PaymentStatus after) {
            return new Decision(after, null, null, false, Optional.empty());
        }
    }
}
