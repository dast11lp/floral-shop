package com.floralshop.backend.ordering.infra.adapter.out.persistence;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

// Repositorio de Spring Data. Detalle de infraestructura, sin visibilidad pública.
interface CustomerOrderJpaRepository extends JpaRepository<CustomerOrderJpaEntity, Long> {

    Optional<CustomerOrderJpaEntity> findByPublicCode(UUID publicCode);

    // PESSIMISTIC_WRITE se traduce en SELECT ... FOR UPDATE: la fila queda bloqueada hasta que termine
    // la transacción, y otra que pida la misma fila espera (como DeliverySlotJpaRepository).
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from CustomerOrderJpaEntity o where o.publicCode = :publicCode")
    Optional<CustomerOrderJpaEntity> findByPublicCodeForUpdate(@Param("publicCode") UUID publicCode);

    // Solo mueve el vencimiento de un pedido que sigue pendiente de pago, y nunca más allá de su tope:
    // la base lo comprueba aunque el servicio ya lo haya calculado. Devuelve cuántas filas cambió (0 o 1).
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update CustomerOrderJpaEntity o set o.holdExpiresAt = :until
            where o.id = :id and o.status = :pending and :until <= o.holdLimitAt
            """)
    int updateHold(@Param("id") long id, @Param("until") Instant until, @Param("pending") OrderStatusColumn pending);

    // Confirma solo un pedido que sigue pendiente de pago y conserva su franja (ADR 0016, D.10): la base lo
    // comprueba aunque el servicio ya lo haya decidido. Solo cambia el estado. Devuelve cuántas filas cambió.
    // clearAutomatically: después, las entidades que la transacción tenía en memoria se vuelven a leer de la base.
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update CustomerOrderJpaEntity o set o.status = :confirmed
            where o.id = :id and o.status = :pending and o.noSlotSince is null
            """)
    int confirmWithSlot(@Param("id") long id, @Param("pending") OrderStatusColumn pending,
                        @Param("confirmed") OrderStatusColumn confirmed);

    // Cambia el estado solo si el pedido sigue en el esperado (ADR 0016, D.8). Solo cambia el estado.
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update CustomerOrderJpaEntity o set o.status = :to where o.id = :id and o.status = :from")
    int changeStatus(@Param("id") long id, @Param("from") OrderStatusColumn from, @Param("to") OrderStatusColumn to);
}