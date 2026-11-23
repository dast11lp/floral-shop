package com.floralshop.backend.payment.application.service;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ApprovalOutcome;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ClosureOutcome;
import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.PaymentIncidents;
import com.floralshop.backend.payment.domain.model.PaymentStatus;

// Lo que decidió la transacción que resuelve un pago con lo que informó la pasarela (ADR 0016, D.4, tabla de
// decisión; F, "El paso 3", tanda 4). Lo usa el coordinador DESPUÉS del commit: para escribir los errores operativos
// (reportTo), para pedir la cancelación del otro intento (A.21) y para saber si hay que reintentar.
// - orderCode: el código público del pedido, sacado del pedido bloqueado (los errores operativos no llevan ids
//   internos de pedidos).
// - before / after: nuestro estado del pago al bloquearlo y al terminar. Iguales si no cambió.
// - approval: qué pasó con el pedido si el pago se aprobó en esta transacción (o si D.10 lo impidió); si no, null.
// - closure: qué pasó con el pedido si el pago se cerró en esta transacción; si no, null.
// - unexpected: la pasarela respondió algo que no cambia nada pero no debería pasar (D.4: un reembolso de un pago
//   pendiente, o un pago PAID que la pasarela da por cerrado).
// - otherAttempt: otro intento del mismo pedido que sigue PENDING después de una aprobación (A.21), sea cual sea el
//   estado del pedido: también si ya estaba pagado o cancelado (decisión del 2026-11-23, opción B).
public record PaymentResolution(UUID orderCode, long paymentId, String providerReference, PaymentStatus before,
                                PaymentStatus after, GatewayStatus received, ApprovalOutcome approval,
                                ClosureOutcome closure, boolean unexpected, Optional<OtherAttempt> otherAttempt) {

    // Otro intento abierto del pedido. Sin referencia (D.3), todavía no se puede cancelar en la pasarela.
    // provider: su pasarela, que puede no ser la del pago aprobado (ADR 0014: varias a la vez). Se cancela en la suya.
    public record OtherAttempt(long paymentId, String provider, String providerReference) {

        public boolean hasReference() {
            return providerReference != null;
        }
    }

    public PaymentResolution {
        Objects.requireNonNull(orderCode, "El código del pedido es obligatorio");
        Objects.requireNonNull(before, "El estado anterior es obligatorio");
        Objects.requireNonNull(after, "El estado final es obligatorio");
        Objects.requireNonNull(received, "Lo que respondió la pasarela es obligatorio");
        Objects.requireNonNull(otherAttempt, "otherAttempt no puede ser null: Optional.empty() si no hay");
    }

    // Si el pago cambió de estado en esta transacción. Los efectos hacia afuera (avisos al cliente o a la florista,
    // P11) solo salen si es true (D.4, paso 6). Guardar solo el estado del proveedor no es un cambio de estado.
    public boolean changed() {
        return before != after;
    }

    // D.10: el pedido estaba pendiente de pago con la marca de "sin franja". No se guardó nada: hay que reintentar
    // (el aviso responde con un error y la pasarela lo reenvía).
    public boolean retryLater() {
        return approval == ApprovalOutcome.SLOT_INCONSISTENT;
    }

    // Escribe los errores operativos y avisos que dejó esta decisión. Se llama después del commit (PaymentIncidents).
    // Las cancelaciones del otro intento no van aquí: las escribe quien las pide, con su resultado.
    public void reportTo(PaymentIncidents incidents) {
        if (retryLater()) {
            incidents.orderSlotInconsistent(orderCode, paymentId, providerReference);
            return;
        }
        if (unexpected) {
            incidents.unexpectedGatewayStatus(orderCode, paymentId, providerReference, before, received);
        }
        if (!changed() || after != PaymentStatus.PAID) {
            return;
        }
        // El pago se aprobó en esta transacción.
        if (before != PaymentStatus.PENDING) {
            incidents.lateApproval(orderCode, paymentId, providerReference, before, approval);
        }
        if (approval == ApprovalOutcome.ORDER_CANCELLED) {
            incidents.paidOnCancelledOrder(orderCode, paymentId, providerReference);
        } else if (approval == ApprovalOutcome.ALREADY_PAID) {
            incidents.secondPaymentApproved(orderCode, paymentId, providerReference);
        }
        if (received.approvedTransactionsAnomaly()) {
            incidents.severalApprovedTransactions(orderCode, paymentId, providerReference);
        }
    }
}
