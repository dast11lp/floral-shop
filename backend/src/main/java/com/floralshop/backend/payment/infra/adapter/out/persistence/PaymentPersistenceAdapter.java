package com.floralshop.backend.payment.infra.adapter.out.persistence;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.PersistenceException;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.GatewayStatus.Outcome;
import com.floralshop.backend.payment.application.port.out.PaymentRepositoryPort;
import com.floralshop.backend.payment.domain.exception.PaymentAlreadyInProgressException;
import com.floralshop.backend.payment.domain.exception.PaymentLockTimeoutException;
import com.floralshop.backend.payment.domain.model.Payment;
import com.floralshop.backend.payment.domain.model.PaymentMethod;
import com.floralshop.backend.payment.domain.model.PaymentStatus;
import com.floralshop.backend.payment.domain.model.PaymentStatusReason;
import com.floralshop.backend.shared.infra.persistence.LockTimeouts;

// Adaptador de salida: guarda y busca pagos con JPA. La transacción la abre el caso de uso (infra/config).
@Repository
class PaymentPersistenceAdapter implements PaymentRepositoryPort {

    // El índice único de la migración V8: un pedido no puede tener dos pagos pendientes.
    private static final String ONE_PENDING_PER_ORDER = "uq_payment_one_pending_per_order";

    private final PaymentJpaRepository jpa;

    // El EntityManager compartido de Spring: se une a la transacción en curso. Hace falta para pasar la espera
    // máxima del bloqueo, que viene de la configuración (una anotación solo admite un valor fijo).
    @PersistenceContext
    private EntityManager em;

    PaymentPersistenceAdapter(PaymentJpaRepository jpa) {
        this.jpa = jpa;
    }

    // Se escribe en la base en el acto (saveAndFlush) para que el índice único actúe dentro de esta misma
    // transacción. Si dos peticiones intentan pagar el mismo pedido a la vez, la segunda choca aquí, antes de
    // llamar a la pasarela, y recibe "ya hay un pago en curso" en vez de un error interno.
    @Override
    public Payment save(Payment payment) {
        try {
            return toDomain(jpa.saveAndFlush(toEntity(payment)));
        } catch (DataIntegrityViolationException ex) {
            if (String.valueOf(ex.getMostSpecificCause().getMessage()).contains(ONE_PENDING_PER_ORDER)) {
                throw new PaymentAlreadyInProgressException();
            }
            throw ex;
        }
    }

    // El candado con una espera máxima (ADR 0016, D.4 y D.7), igual que el del pedido: la pista estándar de JPA,
    // que en PostgreSQL Hibernate aplica por dentro con "set local lock_timeout" solo para esta lectura (aprobado el
    // 2026-11-22). Si se agota la espera, PostgreSQL cancela la lectura (55P03) y la transacción queda inservible:
    // se lanza PaymentLockTimeoutException para que quien llama la deshaga. Hibernate envuelve ese error de formas
    // distintas según si el pago ya se había leído antes; LockTimeouts las reconoce todas. Otros problemas de
    // bloqueo salen tal cual.
    // Con la llave ya tomada, vuelve a leer la fila (refresh): si el pago ya se había leído antes en la misma
    // transacción, Hibernate devolvería la copia vieja que tenía en memoria, no el estado actual ("Cuidado con
    // Hibernate", ADR 0016, F; reforzado el 2026-11-22). Cuesta una lectura corta más. refresh descarta cambios sin
    // guardar de esa fila; no hay ninguno, porque los pagos solo cambian con actualizaciones condicionales (D.8).
    // MANDATORY: sin una transacción abierta, falla.
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Payment> findByIdForUpdate(long paymentId, Duration maxWait) {
        Map<String, Object> hints = Map.of(LockTimeouts.HINT, LockTimeouts.toMillis(maxWait));
        try {
            PaymentJpaEntity locked = em.find(PaymentJpaEntity.class, paymentId, LockModeType.PESSIMISTIC_WRITE,
                    hints);
            if (locked == null) {
                return Optional.empty();
            }
            em.refresh(locked);
            return Optional.of(toDomain(locked));
        } catch (PersistenceException ex) {
            if (LockTimeouts.isLockTimeout(ex)) {
                throw new PaymentLockTimeoutException(paymentId, maxWait);
            }
            throw ex;
        }
    }

    @Override
    public Optional<Payment> findByProviderReference(String provider, String providerReference) {
        return jpa.findByProviderAndProviderReference(provider, providerReference)
                .map(PaymentPersistenceAdapter::toDomain);
    }

    @Override
    public Optional<Payment> findPendingByOrderId(long orderId) {
        return jpa.findByOrderIdAndStatus(orderId, PaymentStatusColumn.PENDING).map(PaymentPersistenceAdapter::toDomain);
    }

    @Override
    public int countAttemptsWithCheckout(long orderId) {
        return Math.toIntExact(jpa.countWithReference(orderId));
    }

    @Override
    public boolean closeHalfCreatedIfOlderThan(long paymentId, Instant createdBefore, Instant resolvedAt) {
        return jpa.closeWithoutReferenceIfOlderThan(paymentId, PaymentStatusColumn.PENDING, createdBefore,
                PaymentStatusColumn.FAILED, PaymentStatusReasonColumn.CREATION_UNCONFIRMED, resolvedAt) == 1;
    }

    @Override
    public boolean attachCheckoutIfPending(long paymentId, String providerReference, String checkoutUrl,
                                           Instant checkoutExpiresAt) {
        return jpa.attachCheckoutIf(paymentId, PaymentStatusColumn.PENDING, providerReference, checkoutUrl,
                checkoutExpiresAt) == 1;
    }

    @Override
    public boolean markFailedIfPending(long paymentId, PaymentStatusReason reason, Instant resolvedAt) {
        return jpa.closeIf(paymentId, PaymentStatusColumn.PENDING, PaymentStatusColumn.FAILED,
                PaymentStatusReasonColumn.valueOf(reason.name()), resolvedAt) == 1;
    }

    // Las cuatro operaciones de D.4 (ver PaymentRepositoryPort). Primero revisan el resultado, antes de tocar la base:
    // así un UNRECOGNIZED nunca llega a una sentencia, aunque quien llama se equivoque (la primera barrera es que el
    // aviso no abre la transacción con él). Los mensajes no incluyen los valores del proveedor.
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean markPaidIf(long paymentId, PaymentStatus expected, GatewayStatus status, Instant resolvedAt) {
        requireOutcome(status, Outcome.APPROVED);
        Objects.requireNonNull(expected, "El estado esperado es obligatorio");
        Objects.requireNonNull(resolvedAt, "La hora es obligatoria");
        if (!expected.canTransitionTo(PaymentStatus.PAID)) {
            throw new IllegalArgumentException("Un pago " + expected + " no puede pasar a PAID");
        }
        return jpa.resolveIf(paymentId, PaymentStatusColumn.valueOf(expected.name()), PaymentStatusColumn.PAID,
                status.providerStatus(), status.providerStatusDetail(), resolvedAt) == 1;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean closeIfPending(long paymentId, GatewayStatus status, Instant resolvedAt) {
        requireOutcome(status, Outcome.EXPIRED, Outcome.CANCELLED);
        Objects.requireNonNull(resolvedAt, "La hora es obligatoria");
        PaymentStatusColumn next = status.outcome() == Outcome.EXPIRED
                ? PaymentStatusColumn.EXPIRED : PaymentStatusColumn.CANCELLED;
        return jpa.resolveIf(paymentId, PaymentStatusColumn.PENDING, next, status.providerStatus(),
                status.providerStatusDetail(), resolvedAt) == 1;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean markRefundedIfPaid(long paymentId, GatewayStatus status) {
        requireOutcome(status, Outcome.REFUNDED);
        return jpa.refundIf(paymentId, PaymentStatusColumn.PAID, PaymentStatusColumn.REFUNDED,
                status.providerStatus(), status.providerStatusDetail()) == 1;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean recordProviderStatusIfPending(long paymentId, GatewayStatus status) {
        requireOutcome(status, Outcome.UNCHANGED);
        return jpa.recordProviderStatusIf(paymentId, PaymentStatusColumn.PENDING, status.providerStatus(),
                status.providerStatusDetail()) == 1;
    }

    private static void requireOutcome(GatewayStatus status, Outcome... allowed) {
        Objects.requireNonNull(status, "El resultado de la pasarela es obligatorio");
        for (Outcome outcome : allowed) {
            if (status.outcome() == outcome) {
                return;
            }
        }
        throw new IllegalArgumentException("Esta operación no acepta un resultado " + status.outcome());
    }

    private static PaymentJpaEntity toEntity(Payment p) {
        return new PaymentJpaEntity(p.id(), p.orderId(), p.provider(), PaymentMethodColumn.valueOf(p.method().name()),
                PaymentStatusColumn.valueOf(p.status().name()), p.amount(), p.providerReference(), p.checkoutUrl());
    }

    private static Payment toDomain(PaymentJpaEntity e) {
        return new Payment(e.getId(), e.getOrderId(), e.getProvider(), PaymentMethod.valueOf(e.getMethod().name()),
                PaymentStatus.valueOf(e.getStatus().name()), e.getAmount(), e.getProviderReference(),
                e.getCheckoutUrl());
    }
}
