package com.floralshop.backend.ordering.infra.adapter.out.persistence;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.floralshop.backend.ordering.application.port.out.OrderRepositoryPort;
import com.floralshop.backend.ordering.domain.model.Order;
import com.floralshop.backend.ordering.domain.model.OrderStatus;

// Adaptador de salida: guarda pedidos con JPA. La transacción la abre el caso de uso (infra/config).
@Repository
class OrderPersistenceAdapter implements OrderRepositoryPort {

    private final CustomerOrderJpaRepository jpa;
    private final OrderPersistenceMapper mapper = new OrderPersistenceMapper();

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

    // MANDATORY: sin una transacción abierta, falla. Un candado que se suelta al instante no protege nada.
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Order> findByPublicCodeForUpdate(UUID publicCode) {
        return jpa.findByPublicCodeForUpdate(publicCode).map(mapper::toDomain);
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