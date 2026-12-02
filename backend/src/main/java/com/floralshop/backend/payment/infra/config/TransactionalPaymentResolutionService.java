package com.floralshop.backend.payment.infra.config;

import java.time.Clock;
import java.time.Duration;

import org.springframework.transaction.annotation.Transactional;

import com.floralshop.backend.ordering.application.service.OrderLockService;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService;
import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.PaymentRepositoryPort;
import com.floralshop.backend.payment.application.service.PaymentResolution;
import com.floralshop.backend.payment.application.service.PaymentResolutionService;

// Misma lógica que PaymentResolutionService, en una transacción corta (ADR 0011 y ADR 0016, D.4, paso 5): los dos
// bloqueos, el pedido y el pago se guardan juntos, o nada. Cualquier error la deshace entera. No añade lógica.
class TransactionalPaymentResolutionService extends PaymentResolutionService {

    TransactionalPaymentResolutionService(OrderLockService orderLocks, OrderPaymentOutcomeService orderOutcomes,
                                          PaymentRepositoryPort payments, Clock clock, Duration lockTimeout) {
        super(orderLocks, orderOutcomes, payments, clock, lockTimeout);
    }

    @Override
    @Transactional
    public PaymentResolution resolve(long paymentId, long orderId, GatewayStatus status) {
        return super.resolve(paymentId, orderId, status);
    }
}
