package com.floralshop.backend.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.floralshop.backend.ordering.application.service.OrderQueryService;
import com.floralshop.backend.ordering.domain.exception.OrderLockTimeoutException;
import com.floralshop.backend.ordering.domain.exception.OrderStatusConflictException;
import com.floralshop.backend.ordering.domain.model.OrderStatus;
import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.GatewayStatus.Outcome;
import com.floralshop.backend.payment.application.port.out.PaymentGateway;
import com.floralshop.backend.payment.application.port.out.PaymentIncidents;
import com.floralshop.backend.payment.application.port.out.PaymentRepositoryPort;
import com.floralshop.backend.payment.application.service.ResolvePaymentService.Result;
import com.floralshop.backend.payment.domain.exception.PaymentGatewayException;
import com.floralshop.backend.payment.domain.exception.PaymentLockTimeoutException;
import com.floralshop.backend.payment.domain.model.Payment;
import com.floralshop.backend.payment.domain.model.PaymentMethod;
import com.floralshop.backend.payment.domain.model.PaymentStatus;

// Qué hace el coordinador con cada falla de la transacción (decisión 3 de la tanda 5). Los casos que se pueden
// provocar en la base (bloqueos, un pedido que no existe) se prueban con PostgreSQL real en
// ResolvePaymentIntegrationTest. Estos no se pueden provocar desde afuera: con los dos bloqueos puestos, un cambio que
// no se aplica es un error de código. Aquí la transacción se simula para lanzar cada uno.
@ExtendWith(MockitoExtension.class)
class ResolvePaymentServiceTest {

    private static final String REFERENCE = "ORDTST01ABC";
    private static final GatewayStatus APPROVED = GatewayStatus.of(Outcome.APPROVED, "processed", "accredited");

    @Mock PaymentRepositoryPort payments;
    @Mock PaymentResolutionService resolutions;
    @Mock OrderQueryService orders;
    @Mock PaymentIncidents incidents;
    @Mock PaymentGateway gateway;

    private ResolvePaymentService coordinator;

    @BeforeEach
    void setUp() {
        when(gateway.provider()).thenReturn("mercadopago");
        when(gateway.isConfigured()).thenReturn(true);
        coordinator = new ResolvePaymentService(payments, new PaymentGatewayRegistry(List.of(gateway)), resolutions,
                orders, incidents);
        Payment payment = new Payment(7L, 42L, "mercadopago", PaymentMethod.CARD, PaymentStatus.PENDING,
                new BigDecimal("68000"), REFERENCE, "https://mp/pay");
        when(payments.findByProviderReference("mercadopago", REFERENCE)).thenReturn(Optional.of(payment));
        when(gateway.queryStatus(REFERENCE)).thenReturn(APPROVED);
    }

    @Test
    void aChangeThatDidNotApplyIsAFailure() {
        when(resolutions.resolve(7L, 42L, APPROVED)).thenThrow(new IllegalStateException("El pago 7 no cambió"));

        assertThat(coordinator.process("mercadopago", REFERENCE)).isEqualTo(Result.RETRY_LATER);

        verify(incidents).resolutionFailed(7L, REFERENCE, "IllegalStateException");
        verifyNoMoreInteractions(incidents);
    }

    @Test
    void anOrderThatDidNotChangeIsAFailure() {
        when(resolutions.resolve(7L, 42L, APPROVED)).thenThrow(new OrderStatusConflictException(
                UUID.fromString("7f2c0000-0000-4000-8000-000000000001"), OrderStatus.PENDING_PAYMENT,
                OrderStatus.CONFIRMED));

        assertThat(coordinator.process("mercadopago", REFERENCE)).isEqualTo(Result.RETRY_LATER);

        verify(incidents).resolutionFailed(7L, REFERENCE, "OrderStatusConflictException");
        verifyNoMoreInteractions(incidents);
    }

    @Test
    void bothLockTimeoutsMeanBusy() {
        when(resolutions.resolve(7L, 42L, APPROVED))
                .thenThrow(new OrderLockTimeoutException(42L, Duration.ofSeconds(5)))
                .thenThrow(new PaymentLockTimeoutException(7L, Duration.ofSeconds(5)));

        assertThat(coordinator.process("mercadopago", REFERENCE)).isEqualTo(Result.RETRY_LATER);
        assertThat(coordinator.process("mercadopago", REFERENCE)).isEqualTo(Result.RETRY_LATER);

        verify(incidents, times(2)).resolutionBusy(7L, REFERENCE);
        verifyNoMoreInteractions(incidents);
    }

    // Lo que no está en la lista (por ejemplo, la base sin conexión, que llega como un error de Spring, o un error de
    // programación) sigue de largo: lo responde y lo escribe la recepción (paso 4).
    @Test
    void anythingElseIsNotCaught() {
        RuntimeException unexpected = new RuntimeException("sin conexión");
        when(resolutions.resolve(7L, 42L, APPROVED)).thenThrow(unexpected);

        assertThatThrownBy(() -> coordinator.process("mercadopago", REFERENCE)).isSameAs(unexpected);
        verifyNoMoreInteractions(incidents);
    }

    // La transacción no se abre si la pasarela no respondió.
    @Test
    void noTransactionWhenTheGatewayDoesNotAnswer() {
        when(gateway.queryStatus(REFERENCE)).thenThrow(
                new PaymentGatewayException("no respondió", null));

        assertThat(coordinator.process("mercadopago", REFERENCE)).isEqualTo(Result.RETRY_LATER);

        verifyNoMoreInteractions(resolutions);
        verify(orders, never()).getById(anyLong());
        verify(incidents).gatewayQueryFailed(7L, REFERENCE, "no respondió");
        verifyNoMoreInteractions(incidents);
    }
}
