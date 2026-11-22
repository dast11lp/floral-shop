package com.floralshop.backend.ordering.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.floralshop.backend.ordering.application.port.out.OrderRepositoryPort;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ApprovalOutcome;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ClosureOutcome;
import com.floralshop.backend.ordering.domain.exception.OrderStatusConflictException;
import com.floralshop.backend.ordering.domain.model.CustomerContact;
import com.floralshop.backend.ordering.domain.model.Order;
import com.floralshop.backend.ordering.domain.model.OrderLine;
import com.floralshop.backend.ordering.domain.model.OrderStatus;

// El criterio común de D.10 y el cierre de A.16 (ADR 0016): cada estado del pedido da su resultado, y solo se
// escribe cuando la decisión es cambiar. Java puro, con el puerto simulado.
@ExtendWith(MockitoExtension.class)
class OrderPaymentOutcomeServiceTest {

    private static final long ID = 42L;
    private static final UUID CODE = UUID.fromString("3f1c2a7e-8b4d-4e21-9a55-0c6f1d2e3b4a");
    private static final Instant CREATED = Instant.parse("2026-12-10T15:00:00Z");
    private static final Instant NO_SLOT_SINCE = CREATED.plusSeconds(20 * 60);

    @Mock
    OrderRepositoryPort orders;

    private OrderPaymentOutcomeService service() {
        return new OrderPaymentOutcomeService(orders);
    }

    private static Order order(OrderStatus status, Instant noSlotSince) {
        return new Order(ID, CODE, status, new CustomerContact("Ana", "ana@example.com", "3000000000"),
                "Calle 1 # 2-3", 1L, "Chapinero", new BigDecimal("15000"), 9L, LocalDate.of(2026, 12, 16),
                LocalTime.of(9, 0), LocalTime.of(11, 0), 24, 2,
                List.of(new OrderLine(5L, "Ramo de rosas", "Grande", new BigDecimal("130000"), 1, 24, 2)),
                CREATED.plusSeconds(15 * 60), CREATED.plusSeconds(51 * 60), noSlotSince);
    }

    // ---- Aprobación ----

    @Test
    void aPendingOrderWithItsSlotIsConfirmed() {
        when(orders.confirmWithSlot(ID)).thenReturn(true);

        assertThat(service().applyApproval(order(OrderStatus.PENDING_PAYMENT, null)))
                .isEqualTo(ApprovalOutcome.CONFIRMED);
        verify(orders).confirmWithSlot(ID);
    }

    // D.10: con la marca anotada no se toca nada; quien llama no guarda el pago y pide revisión humana.
    @Test
    void aPendingOrderWithTheNoSlotMarkIsInconsistentAndNothingIsWritten() {
        assertThat(service().applyApproval(order(OrderStatus.PENDING_PAYMENT, NO_SLOT_SINCE)))
                .isEqualTo(ApprovalOutcome.SLOT_INCONSISTENT);
        verifyNoInteractions(orders);
    }

    @Test
    void anOrderWithoutSlotBecomesPaidWithoutSlot() {
        when(orders.changeStatus(ID, OrderStatus.PENDING_PAYMENT_NO_SLOT, OrderStatus.PAID_WITHOUT_SLOT))
                .thenReturn(true);

        assertThat(service().applyApproval(order(OrderStatus.PENDING_PAYMENT_NO_SLOT, NO_SLOT_SINCE)))
                .isEqualTo(ApprovalOutcome.PAID_WITHOUT_SLOT);
        verify(orders).changeStatus(ID, OrderStatus.PENDING_PAYMENT_NO_SLOT, OrderStatus.PAID_WITHOUT_SLOT);
    }

    // A.22: otro pago ya lo dejó pagado. El pedido no cambia.
    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"CONFIRMED", "PAID_WITHOUT_SLOT"})
    void anOrderAlreadyPaidIsReportedAndNotChanged(OrderStatus status) {
        assertThat(service().applyApproval(order(status, NO_SLOT_SINCE))).isEqualTo(ApprovalOutcome.ALREADY_PAID);
        verifyNoInteractions(orders);
    }

    // A.21: se cobró un pedido cancelado. El pedido no cambia.
    @Test
    void aCancelledOrderIsReportedAndNotChanged() {
        assertThat(service().applyApproval(order(OrderStatus.CANCELLED, null)))
                .isEqualTo(ApprovalOutcome.ORDER_CANCELLED);
        verifyNoInteractions(orders);
    }

    // Si la base no cambió ninguna fila, no se sigue como si hubiera cambiado: se lanza para deshacer todo.
    @Test
    void aConfirmationThatChangesNoRowIsAConflict() {
        when(orders.confirmWithSlot(ID)).thenReturn(false);

        assertThatThrownBy(() -> service().applyApproval(order(OrderStatus.PENDING_PAYMENT, null)))
                .isInstanceOf(OrderStatusConflictException.class)
                .hasMessageContaining(CODE.toString())
                .hasMessageNotContaining("Ana");
    }

    @Test
    void aPaidWithoutSlotThatChangesNoRowIsAConflict() {
        when(orders.changeStatus(ID, OrderStatus.PENDING_PAYMENT_NO_SLOT, OrderStatus.PAID_WITHOUT_SLOT))
                .thenReturn(false);

        assertThatThrownBy(() -> service().applyApproval(order(OrderStatus.PENDING_PAYMENT_NO_SLOT, NO_SLOT_SINCE)))
                .isInstanceOf(OrderStatusConflictException.class);
    }

    // ---- Cierre sin aprobación ----

    // A.16: el pedido sin franja se cancela; la franja ya estaba libre.
    @Test
    void anOrderWithoutSlotIsCancelledWhenItsAttemptCloses() {
        when(orders.changeStatus(ID, OrderStatus.PENDING_PAYMENT_NO_SLOT, OrderStatus.CANCELLED)).thenReturn(true);

        assertThat(service().applyClosure(order(OrderStatus.PENDING_PAYMENT_NO_SLOT, NO_SLOT_SINCE)))
                .isEqualTo(ClosureOutcome.CANCELLED);
        verify(orders).changeStatus(ID, OrderStatus.PENDING_PAYMENT_NO_SLOT, OrderStatus.CANCELLED);
    }

    // Cualquier otro estado no cambia: un pedido pendiente con su franja lo decide el job (A.12).
    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = "PENDING_PAYMENT_NO_SLOT", mode = EnumSource.Mode.EXCLUDE)
    void anyOtherOrderIsUnchangedWhenAnAttemptCloses(OrderStatus status) {
        assertThat(service().applyClosure(order(status, null))).isEqualTo(ClosureOutcome.UNCHANGED);
        verifyNoInteractions(orders);
    }

    // Tampoco un pedido pendiente con la marca: el aviso nunca cancela ni libera ese caso (D.9 y D.10).
    @Test
    void aPendingOrderWithTheNoSlotMarkIsUnchangedWhenAnAttemptCloses() {
        assertThat(service().applyClosure(order(OrderStatus.PENDING_PAYMENT, NO_SLOT_SINCE)))
                .isEqualTo(ClosureOutcome.UNCHANGED);
        verifyNoInteractions(orders);
    }

    @Test
    void aCancellationThatChangesNoRowIsAConflict() {
        when(orders.changeStatus(ID, OrderStatus.PENDING_PAYMENT_NO_SLOT, OrderStatus.CANCELLED)).thenReturn(false);

        assertThatThrownBy(() -> service().applyClosure(order(OrderStatus.PENDING_PAYMENT_NO_SLOT, NO_SLOT_SINCE)))
                .isInstanceOf(OrderStatusConflictException.class);
    }

    // ---- Datos de entrada ----

    @Test
    void anOrderThatDidNotComeFromTheDatabaseIsAProgrammingError() {
        Order unsaved = new Order(null, CODE, OrderStatus.PENDING_PAYMENT,
                new CustomerContact("Ana", "ana@example.com", "3000000000"), "Calle 1 # 2-3", 1L, "Chapinero",
                new BigDecimal("15000"), 9L, LocalDate.of(2026, 12, 16), LocalTime.of(9, 0), LocalTime.of(11, 0),
                24, 2, List.of(new OrderLine(5L, "Ramo de rosas", "Grande", new BigDecimal("130000"), 1, 24, 2)),
                CREATED.plusSeconds(15 * 60), CREATED.plusSeconds(51 * 60), null);

        assertThatThrownBy(() -> service().applyApproval(unsaved)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> service().applyApproval(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> service().applyClosure(null)).isInstanceOf(NullPointerException.class);
    }
}
