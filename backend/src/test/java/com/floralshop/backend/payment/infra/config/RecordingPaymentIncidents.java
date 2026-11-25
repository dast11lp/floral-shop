package com.floralshop.backend.payment.infra.config;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ApprovalOutcome;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ClosureOutcome;
import com.floralshop.backend.payment.application.port.out.CancelResult;
import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.NotificationRejection;
import com.floralshop.backend.payment.application.port.out.PaymentIncidents;
import com.floralshop.backend.payment.domain.model.PaymentStatus;

// Un PaymentIncidents que solo anota qué se pidió, una línea de texto por llamada, en orden. Para las pruebas de la
// transacción (tanda 4), del coordinador (tanda 5) y de la recepción de avisos (paso 4). Admite llamadas desde varios
// hilos.
public final class RecordingPaymentIncidents implements PaymentIncidents {

    public final List<String> calls = new CopyOnWriteArrayList<>();

    public void clear() {
        calls.clear();
    }

    @Override
    public void orderSlotInconsistent(UUID orderCode, long paymentId, String providerReference) {
        calls.add("orderSlotInconsistent " + orderCode + " " + paymentId + " " + providerReference);
    }

    @Override
    public void paidOnCancelledOrder(UUID orderCode, long paymentId, String providerReference) {
        calls.add("paidOnCancelledOrder " + orderCode + " " + paymentId + " " + providerReference);
    }

    @Override
    public void secondPaymentApproved(UUID orderCode, long paymentId, String providerReference) {
        calls.add("secondPaymentApproved " + orderCode + " " + paymentId + " " + providerReference);
    }

    @Override
    public void severalApprovedTransactions(UUID orderCode, long paymentId, String providerReference) {
        calls.add("severalApprovedTransactions " + orderCode + " " + paymentId + " " + providerReference);
    }

    @Override
    public void unexpectedGatewayStatus(UUID orderCode, long paymentId, String providerReference,
                                        PaymentStatus ours, GatewayStatus received) {
        calls.add("unexpectedGatewayStatus " + orderCode + " " + paymentId + " " + providerReference + " " + ours
                + " " + received.outcome());
    }

    @Override
    public void lateApproval(UUID orderCode, long paymentId, String providerReference, PaymentStatus previous,
                             ApprovalOutcome orderOutcome) {
        calls.add("lateApproval " + orderCode + " " + paymentId + " " + providerReference + " " + previous + " "
                + orderOutcome);
    }

    @Override
    public void otherAttemptCancellation(UUID orderCode, long otherPaymentId, String otherProviderReference,
                                         CancelResult result) {
        calls.add("otherAttemptCancellation " + orderCode + " " + otherPaymentId + " " + otherProviderReference + " "
                + (result == null ? "null" : result.outcome()));
    }

    @Override
    public void otherAttemptCannotBeCancelled(UUID orderCode, long otherPaymentId) {
        calls.add("otherAttemptCannotBeCancelled " + orderCode + " " + otherPaymentId);
    }

    @Override
    public void unknownReference(String provider, String providerReference) {
        calls.add("unknownReference " + provider + " " + providerReference);
    }

    @Override
    public void resolutionBusy(long paymentId, String providerReference) {
        calls.add("resolutionBusy " + paymentId + " " + providerReference);
    }

    @Override
    public void resolutionFailed(long paymentId, String providerReference, String cause) {
        calls.add("resolutionFailed " + paymentId + " " + providerReference + " " + cause);
    }

    @Override
    public void gatewayQueryFailed(long paymentId, String providerReference, String failure) {
        calls.add("gatewayQueryFailed " + paymentId + " " + providerReference + " " + failure);
    }

    @Override
    public void paymentStatusChanged(UUID orderCode, long paymentId, String providerReference, PaymentStatus before,
                                     PaymentStatus after, ApprovalOutcome orderApproval,
                                     ClosureOutcome orderClosure) {
        calls.add("paymentStatusChanged " + orderCode + " " + paymentId + " " + providerReference + " " + before + " "
                + after + " " + orderApproval + " " + orderClosure);
    }

    @Override
    public void notificationRejected(String provider, NotificationRejection reason, String providerReference,
                                     String timestamp, boolean requestIdPresent) {
        calls.add("notificationRejected " + provider + " " + reason + " " + providerReference + " " + timestamp + " "
                + requestIdPresent);
    }

    @Override
    public void notificationWithoutReference(String provider) {
        calls.add("notificationWithoutReference " + provider);
    }
}
