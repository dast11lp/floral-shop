package com.floralshop.backend.ordering.infra.adapter.out.persistence;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.PersistenceException;

import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.floralshop.backend.ordering.application.port.out.OrderRepositoryPort;
import com.floralshop.backend.ordering.domain.exception.OrderLockTimeoutException;
import com.floralshop.backend.ordering.domain.model.Order;
import com.floralshop.backend.ordering.domain.model.OrderStatus;
import com.floralshop.backend.shared.infra.persistence.LockTimeouts;

// Adaptador de salida: guarda pedidos con JPA. La transacción la abre el caso de uso (infra/config).
@Repository
class OrderPersistenceAdapter implements OrderRepositoryPort {

    private final CustomerOrderJpaRepository jpa;
    private final OrderPersistenceMapper mapper = new OrderPersistenceMapper();

    // El EntityManager compartido de Spring: se une a la transacción en curso. Hace falta para pasar la espera
    // máxima del bloqueo, que viene de la configuración (una anotación solo admite un valor fijo).
    @PersistenceContext
    private EntityManager em;

    OrderPersistenceAdapter(CustomerOrderJpaRepository jpa) {
        this.jpa = jpa;
    }

    @Override
    public Order save(Order order) {
        return mapper.toDomain(jpa.save(mapper.toEntity(order)));
    }

    // Trae también las líneas: si no hay una transacción abierta, se abre una solo de lectura.
    @Override
    @Transactional(readOnly = true)
    public Optional<Order> findByPublicCode(UUID publicCode) {
        return jpa.findByPublicCode(publicCode).map(mapper::toDomain);
    }

    // Sin candado. Igual que findByPublicCode: trae también las líneas, con una transacción de solo lectura si no
    // hay una abierta.
    @Override
    @Transactional(readOnly = true)
    public Optional<Order> findById(long orderId) {
        return jpa.findById(orderId).map(mapper::toDomain);
    }

    // MANDATORY: sin una transacción abierta, falla. Un candado que se suelta al instante no protege nada.
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Order> findByPublicCodeForUpdate(UUID publicCode) {
        return jpa.findByPublicCodeForUpdate(publicCode).map(mapper::toDomain);
    }

    // El candado con una espera máxima (ADR 0016, D.4 y D.7). Usa la pista estándar de JPA, sin SQL nativo. En
    // PostgreSQL, Hibernate la aplica por dentro: lee lock_timeout, pone "set local lock_timeout" solo para esta
    // lectura y después deja el valor que había (aprobado el 2026-11-22). Si se agota la espera, PostgreSQL cancela
    // la lectura (55P03) y la transacción queda inservible: se lanza OrderLockTimeoutException para que quien llama
    // la deshaga. Hibernate envuelve ese error de formas distintas según si el pedido ya se había leído antes;
    // LockTimeouts las reconoce todas. Otros problemas de bloqueo (por ejemplo, un interbloqueo) salen tal cual.
    // Con la llave ya tomada, vuelve a leer la fila (refresh): si el pedido ya se había leído antes en la misma
    // transacción, Hibernate devolvería la copia vieja que tenía en memoria, no el estado actual ("Cuidado con
    // Hibernate", ADR 0016, F; reforzado el 2026-11-22). Cuesta una lectura corta más. refresh descarta cambios sin
    // guardar del pedido y de sus líneas; no hay ninguno, porque el estado del pedido solo cambia con
    // actualizaciones condicionales (D.8).
    // MANDATORY: sin una transacción abierta, falla.
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Order> findByIdForUpdate(long orderId, Duration maxWait) {
        Map<String, Object> hints = Map.of(LockTimeouts.HINT, LockTimeouts.toMillis(maxWait));
        try {
            CustomerOrderJpaEntity locked = em.find(CustomerOrderJpaEntity.class, orderId,
                    LockModeType.PESSIMISTIC_WRITE, hints);
            if (locked == null) {
                return Optional.empty();
            }
            em.refresh(locked);
            return Optional.of(mapper.toDomain(locked));
        } catch (PersistenceException ex) {
            if (LockTimeouts.isLockTimeout(ex)) {
                throw new OrderLockTimeoutException(orderId, maxWait);
            }
            throw ex;
        }
    }

    // Se une a la transacción de quien lo llama (iniciar un pago); si no hay ninguna, abre una propia.
    @Override
    @Transactional
    public boolean updateHold(long orderId, Instant holdExpiresAt) {
        return jpa.updateHold(orderId, holdExpiresAt, OrderStatusColumn.PENDING_PAYMENT) == 1;
    }

    // MANDATORY: los cambios de estado por un pago van en la transacción de quien los pide, con el pedido
    // bloqueado y junto con el cambio del pago (ADR 0016, D.5 y D.7). Sin una transacción abierta, falla.
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean confirmWithSlot(long orderId) {
        return jpa.confirmWithSlot(orderId, OrderStatusColumn.PENDING_PAYMENT, OrderStatusColumn.CONFIRMED) == 1;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean changeStatus(long orderId, OrderStatus from, OrderStatus to) {
        return jpa.changeStatus(orderId, OrderStatusColumn.valueOf(from.name()), OrderStatusColumn.valueOf(to.name()))
                == 1;
    }
}