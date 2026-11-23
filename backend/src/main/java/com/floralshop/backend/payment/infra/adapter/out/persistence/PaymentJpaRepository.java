package com.floralshop.backend.payment.infra.adapter.out.persistence;

import java.time.Instant;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

// Repositorio de Spring Data. Detalle de infraestructura, sin visibilidad pública.
// Todos los valores van como parámetros (:nombre), nunca pegados en el texto: así no hay inyección SQL.
interface PaymentJpaRepository extends JpaRepository<PaymentJpaEntity, Long> {

    Optional<PaymentJpaEntity> findByOrderIdAndStatus(Long orderId, PaymentStatusColumn status);

    // Usa la restricción única uq_payment_provider_reference (V8): a lo sumo un pago por pasarela y referencia.
    Optional<PaymentJpaEntity> findByProviderAndProviderReference(String provider, String providerReference);

    // Usa el índice ix_payment_order (V10).
    @Query("select count(p) from PaymentJpaEntity p where p.orderId = :orderId and p.providerReference is not null")
    long countWithReference(@Param("orderId") long orderId);

    // Actualizaciones condicionales de una sola fila (ADR 0016, D.8): la base revisa el estado y cambia
    // la fila en la misma sentencia, así que nada se cuela entre la revisión y el cambio.
    // Devuelven cuántas filas cambiaron: 1, o 0 si el pago ya no estaba como se esperaba.
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update PaymentJpaEntity p
            set p.providerReference = :reference, p.checkoutUrl = :url, p.checkoutExpiresAt = :expiresAt
            where p.id = :id and p.status = :expected
            """)
    int attachCheckoutIf(@Param("id") long id, @Param("expected") PaymentStatusColumn expected,
                         @Param("reference") String reference, @Param("url") String url,
                         @Param("expiresAt") Instant expiresAt);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update PaymentJpaEntity p set p.status = :next, p.statusReason = :reason, p.resolvedAt = :resolvedAt
            where p.id = :id and p.status = :expected
            """)
    int closeIf(@Param("id") long id, @Param("expected") PaymentStatusColumn expected,
                @Param("next") PaymentStatusColumn next, @Param("reason") PaymentStatusReasonColumn reason,
                @Param("resolvedAt") Instant resolvedAt);

    // Resuelve un pago con lo que informó la pasarela (ADR 0016, D.4): a PAID, EXPIRED o CANCELLED, con el estado del
    // proveedor y la hora. Exige que tenga referencia: un pago sin cobro no tiene estado en la pasarela, y un FAILED
    // sin referencia nunca pasa a PAID (A.21). Borra el motivo, que solo explica un FAILED.
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update PaymentJpaEntity p
            set p.status = :next, p.statusReason = null, p.resolvedAt = :resolvedAt,
                p.providerStatus = :providerStatus, p.providerStatusDetail = :providerStatusDetail
            where p.id = :id and p.status = :expected and p.providerReference is not null
            """)
    int resolveIf(@Param("id") long id, @Param("expected") PaymentStatusColumn expected,
                  @Param("next") PaymentStatusColumn next, @Param("providerStatus") String providerStatus,
                  @Param("providerStatusDetail") String providerStatusDetail, @Param("resolvedAt") Instant resolvedAt);

    // PAID → REFUNDED (A.4). La hora de resolución no cambia: el reembolso no resuelve el intento (su fecha, P9).
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update PaymentJpaEntity p
            set p.status = :next, p.providerStatus = :providerStatus, p.providerStatusDetail = :providerStatusDetail
            where p.id = :id and p.status = :expected
            """)
    int refundIf(@Param("id") long id, @Param("expected") PaymentStatusColumn expected,
                 @Param("next") PaymentStatusColumn next, @Param("providerStatus") String providerStatus,
                 @Param("providerStatusDetail") String providerStatusDetail);

    // Solo el estado del proveedor, sin cambiar el estado interno (D.4, "sin cambio"; D.1).
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update PaymentJpaEntity p
            set p.providerStatus = :providerStatus, p.providerStatusDetail = :providerStatusDetail
            where p.id = :id and p.status = :expected
            """)
    int recordProviderStatusIf(@Param("id") long id, @Param("expected") PaymentStatusColumn expected,
                               @Param("providerStatus") String providerStatus,
                               @Param("providerStatusDetail") String providerStatusDetail);

    // Como closeIf, pero además exige que no tenga referencia y que se haya creado antes de createdBefore (D.3).
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update PaymentJpaEntity p set p.status = :next, p.statusReason = :reason, p.resolvedAt = :resolvedAt
            where p.id = :id and p.status = :expected and p.providerReference is null
              and p.createdAt < :createdBefore
            """)
    int closeWithoutReferenceIfOlderThan(@Param("id") long id, @Param("expected") PaymentStatusColumn expected,
                                         @Param("createdBefore") Instant createdBefore,
                                         @Param("next") PaymentStatusColumn next,
                                         @Param("reason") PaymentStatusReasonColumn reason,
                                         @Param("resolvedAt") Instant resolvedAt);
}
