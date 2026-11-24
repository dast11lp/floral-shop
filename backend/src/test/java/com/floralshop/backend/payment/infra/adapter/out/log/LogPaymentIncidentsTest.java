package com.floralshop.backend.payment.infra.adapter.out.log;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ApprovalOutcome;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ClosureOutcome;
import com.floralshop.backend.payment.application.port.out.CancelResult;
import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.GatewayStatus.Outcome;
import com.floralshop.backend.payment.application.port.out.NotificationRejection;
import com.floralshop.backend.payment.domain.model.PaymentStatus;

// Los errores operativos de los pagos, leídos del log real (ADR 0016, F, "El paso 3", decisión 1; tanda 3).
// Cada caso: el nivel, la marca de alerta, el pedido, el pago y el cobro. Los valores de fuera, recortados y
// escapados. Y nunca lanza, aunque falte un dato.
class LogPaymentIncidentsTest {

    private static final UUID ORDER = UUID.fromString("4f1c9a2e-0000-4000-8000-00000000b7d1");
    private static final long PAYMENT = 123;
    private static final String REFERENCE = "ORDTST01ABC";

    private final LogPaymentIncidents incidents = new LogPaymentIncidents();
    private final Logger logger = (Logger) LoggerFactory.getLogger(LogPaymentIncidents.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void attach() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(logs);
    }

    private ILoggingEvent only() {
        assertThat(logs.list).hasSize(1);
        return logs.list.get(0);
    }

    private void assertLine(Level level, String prefix, String... parts) {
        ILoggingEvent event = only();
        assertThat(event.getLevel()).isEqualTo(level);
        assertThat(event.getFormattedMessage()).startsWith(prefix).contains(parts).doesNotContain("\n", "\r");
    }

    @Test
    void anInconsistentOrderIsAnErrorWithoutAlert() {
        incidents.orderSlotInconsistent(ORDER, PAYMENT, REFERENCE);

        assertLine(Level.ERROR, "Error operativo: ", "el pedido " + ORDER + " está", "pago 123 (cobro " + REFERENCE + ")",
                "se reintentará", "D.10", "no_slot_since");
    }

    @Test
    void aPaymentOnACancelledOrderIsAnAlert() {
        incidents.paidOnCancelledOrder(ORDER, PAYMENT, REFERENCE);

        assertLine(Level.ERROR, "Error operativo [alerta]: ",
                "pago 123 (cobro " + REFERENCE + ") del pedido " + ORDER, "A.21", "cancelado");
    }

    @Test
    void aSecondApprovedPaymentIsAnAlert() {
        incidents.secondPaymentApproved(ORDER, PAYMENT, REFERENCE);

        assertLine(Level.ERROR, "Error operativo [alerta]: ",
                "pago 123 (cobro " + REFERENCE + ") del pedido " + ORDER, "A.22", "cobro doble");
    }

    @Test
    void severalApprovedTransactionsAreAnAlert() {
        incidents.severalApprovedTransactions(ORDER, PAYMENT, REFERENCE);

        assertLine(Level.ERROR, "Error operativo [alerta]: ",
                "cobro " + REFERENCE + " del pago 123 (pedido " + ORDER + ")", "A.22");
    }

    @Test
    void anUnexpectedStatusIsAnAlertWithWhatArrived() {
        incidents.unexpectedGatewayStatus(ORDER, PAYMENT, REFERENCE, PaymentStatus.PAID,
                GatewayStatus.unrecognized("processed", "partially_refunded"));

        assertLine(Level.ERROR, "Error operativo [alerta]: ",
                "cobro " + REFERENCE + " del pago 123 (pedido " + ORDER + ")", "pago PAID",
                "UNRECOGNIZED", "estado: processed", "detalle: partially_refunded");
    }

    // Lo que trae la pasarela con un resultado no reconocido llega sin comprobar: se escribe recortado y escapado.
    @Test
    void whatArrivedIsClippedAndEscaped() {
        String longDetail = "linea1\nlinea2" + "x".repeat(300);

        incidents.unexpectedGatewayStatus(ORDER, PAYMENT, "ORD\r\nfalso", PaymentStatus.PENDING,
                GatewayStatus.unrecognized("x\u0000y", longDetail));

        assertLine(Level.ERROR, "Error operativo [alerta]: ", "ORD\\r\\nfalso", "x\\u0000y", "linea1\\nlinea2",
                "largo real: 313 caracteres");
    }

    // A.21: queda escrito cómo estaba el pago, porque resolved_at pasa a la hora de la aprobación.
    @Test
    void aLateApprovalIsAWarningWithThePreviousState() {
        incidents.lateApproval(ORDER, PAYMENT, REFERENCE, PaymentStatus.EXPIRED, ApprovalOutcome.CONFIRMED);

        assertLine(Level.WARN, "Aprobación tardía (ADR 0016, A.21): ",
                "pago 123 del pedido " + ORDER + " (cobro " + REFERENCE + ")",
                "estaba EXPIRED", "pasó a PAID", "quedó CONFIRMED");
    }

    // Cada resultado del pedido se describe; ninguno sale vacío ni rompe la línea.
    @ParameterizedTest
    @EnumSource(ApprovalOutcome.class)
    void everyOrderOutcomeIsDescribed(ApprovalOutcome outcome) {
        incidents.lateApproval(ORDER, PAYMENT, REFERENCE, PaymentStatus.CANCELLED, outcome);

        assertThat(only().getFormattedMessage()).contains("el pedido: ").doesNotContain("null");
    }

    // Una cancelación que salió bien, o que encontró el cobro ya cerrado, no es un error.
    @ParameterizedTest
    @EnumSource(value = CancelResult.Outcome.class, names = {"CANCELLED", "ALREADY_CLOSED"})
    void aCancellationThatWorkedIsInfo(CancelResult.Outcome outcome) {
        incidents.otherAttemptCancellation(ORDER, 124, "ORDTST02DEF",
                new CancelResult(outcome, "cancel-" + ORDER + "-124-abc", 200, List.of()));

        assertLine(Level.INFO, "Cancelación del otro intento (pedida por: A.21, al aprobarse otro intento): ",
                "pedido " + ORDER + ", pago 124, cobro ORDTST02DEF, llave cancel-" + ORDER + "-124-abc: "
                        + outcome.name() + " (HTTP 200)");
    }

    // Si no se confirmó, es un error operativo, con el HTTP y los códigos (que ya llegan escapados).
    @ParameterizedTest
    @EnumSource(value = CancelResult.Outcome.class, names = {"NOT_CANCELLABLE", "UNCONFIRMED"})
    void aCancellationThatDidNotWorkIsAnError(CancelResult.Outcome outcome) {
        incidents.otherAttemptCancellation(ORDER, 124, "ORDTST02DEF",
                new CancelResult(outcome, "cancel-key", 409, List.of("order_already_processed")));

        assertLine(Level.ERROR, "Error operativo: ",
                "pedido " + ORDER + ", pago 124, cobro ORDTST02DEF, llave cancel-key: " + outcome.name()
                        + " (HTTP 409, códigos [order_already_processed])");
    }

    @Test
    void aCancellationWithoutAnswerSaysSo() {
        incidents.otherAttemptCancellation(ORDER, 124, "ORDTST02DEF",
                new CancelResult(CancelResult.Outcome.UNCONFIRMED, "cancel-key", null, List.of()));

        assertLine(Level.ERROR, "Error operativo: ", "UNCONFIRMED", "sin respuesta");
    }

    @Test
    void anAttemptWithoutReferenceCannotBeCancelled() {
        incidents.otherAttemptCannotBeCancelled(ORDER, 124);

        assertLine(Level.ERROR, "Error operativo: ",
                "el pedido " + ORDER + " tiene otro intento abierto, el pago 124, sin referencia");
    }

    // Tanda 5. Una referencia desconocida no es un error: es informativa y dice la pasarela.
    @Test
    void anUnknownReferenceIsInfo() {
        incidents.unknownReference("mercadopago", REFERENCE);

        assertLine(Level.INFO, "Aviso de un cobro desconocido: ", "el cobro " + REFERENCE + " (pasarela mercadopago)",
                "No se consultó ni se creó nada", "D.4");
    }

    // La pasarela también viene de fuera (la ruta del aviso): se escapa.
    @Test
    void anUnknownReferenceEscapesTheProvider() {
        incidents.unknownReference("mercado\npago", REFERENCE);

        assertThat(only().getFormattedMessage()).contains("(pasarela mercado\\npago)").doesNotContain("\n");
    }

    @Test
    void anUnknownReferenceWithoutValuesNeverThrows() {
        assertThatCode(() -> incidents.unknownReference(null, null)).doesNotThrowAnyException();

        assertThat(only().getFormattedMessage()).contains("el cobro (sin valor) (pasarela (sin valor))");
    }

    // Un bloqueo agotado es un aviso, no un error, y no lleva el id interno del pedido.
    @Test
    void aBusyPaymentIsAWarning() {
        incidents.resolutionBusy(PAYMENT, REFERENCE);

        assertLine(Level.WARN, "Aviso: ", "el pago 123 (cobro " + REFERENCE + ") estaba ocupado por otro proceso",
                "No se cambió nada; se reintentará", "D.4");
        assertThat(only().getFormattedMessage()).doesNotContain("pedido");
    }

    // Una falla que no debería pasar es un error operativo, sin alerta, con el tipo del error.
    @Test
    void aFailedResolutionIsAnErrorWithItsCause() {
        incidents.resolutionFailed(PAYMENT, REFERENCE, "IllegalStateException");

        assertLine(Level.ERROR, "Error operativo: ",
                "el pago 123 (cobro " + REFERENCE + ") no se pudo resolver (IllegalStateException)",
                "No se cambió nada; se reintentará", "Revisar el pago y su pedido");
    }

    // Decisión 4 de la tanda 5. El texto del adaptador se escribe tal cual: ya viene escapado, y las tildes no se
    // tocan. Solo se cortan los saltos de línea.
    @Test
    void aFailedQueryIsAnErrorWithTheAdapterText() {
        incidents.gatewayQueryFailed(PAYMENT, REFERENCE,
                "Mercado Pago no respondió a la consulta del cobro " + REFERENCE + ": SocketTimeoutException");

        assertLine(Level.ERROR, "Error operativo: ", "la consulta del cobro " + REFERENCE + " del pago 123 falló: "
                        + "Mercado Pago no respondió a la consulta del cobro " + REFERENCE + ": SocketTimeoutException",
                "No se cambió nada; se reintentará", "D.4");
    }

    @Test
    void aFailedQueryCannotBreakTheLine() {
        incidents.gatewayQueryFailed(PAYMENT, REFERENCE, "falla\r\nError operativo: falso");

        assertThat(only().getFormattedMessage()).contains("falla\\r\\nError operativo: falso")
                .doesNotContain("\n", "\r");
    }

    // Decisión 5 de la tanda 5 (D.4, paso 6). Un cambio de estado es informativo y dice qué pasó con el pedido.
    @Test
    void anApprovalIsInfoWithTheOrder() {
        incidents.paymentStatusChanged(ORDER, PAYMENT, REFERENCE, PaymentStatus.PENDING, PaymentStatus.PAID,
                ApprovalOutcome.CONFIRMED, null);

        assertLine(Level.INFO, "Pago resuelto: ", "el pago 123 (cobro " + REFERENCE + ") del pedido " + ORDER
                + " pasó de PENDING a PAID; el pedido: quedó CONFIRMED", "quedan para P11", "D.4, paso 6");
    }

    @Test
    void aClosureSaysWhetherTheOrderWasCancelled() {
        incidents.paymentStatusChanged(ORDER, PAYMENT, REFERENCE, PaymentStatus.PENDING, PaymentStatus.EXPIRED, null,
                ClosureOutcome.CANCELLED);
        incidents.paymentStatusChanged(ORDER, PAYMENT, REFERENCE, PaymentStatus.PENDING, PaymentStatus.CANCELLED,
                null, ClosureOutcome.UNCHANGED);

        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).satisfiesExactly(
                line -> assertThat(line).contains("pasó de PENDING a EXPIRED; el pedido: quedó CANCELLED (A.16)"),
                line -> assertThat(line).contains("pasó de PENDING a CANCELLED; el pedido: no cambió"));
    }

    @Test
    void aRefundSaysTheOrderDidNotChange() {
        incidents.paymentStatusChanged(ORDER, PAYMENT, REFERENCE, PaymentStatus.PAID, PaymentStatus.REFUNDED, null,
                null);

        assertLine(Level.INFO, "Pago resuelto: ", "pasó de PAID a REFUNDED; el pedido: no cambió");
    }

    // En TODOS los casos la referencia del cobro pasa por LogSafe: una con saltos de línea no parte la línea del log
    // ni inventa una línea falsa.
    @Test
    void everyMethodEscapesTheReference() {
        String reference = "ORD\r\nError operativo: falso";

        incidents.orderSlotInconsistent(ORDER, PAYMENT, reference);
        incidents.paidOnCancelledOrder(ORDER, PAYMENT, reference);
        incidents.secondPaymentApproved(ORDER, PAYMENT, reference);
        incidents.severalApprovedTransactions(ORDER, PAYMENT, reference);
        incidents.unexpectedGatewayStatus(ORDER, PAYMENT, reference, PaymentStatus.PENDING,
                GatewayStatus.of(Outcome.REFUNDED, "refunded", "refunded"));
        incidents.lateApproval(ORDER, PAYMENT, reference, PaymentStatus.FAILED, ApprovalOutcome.CONFIRMED);
        incidents.otherAttemptCancellation(ORDER, PAYMENT, reference,
                new CancelResult(CancelResult.Outcome.CANCELLED, "cancel-key", 200, List.of()));
        incidents.otherAttemptCancellation(ORDER, PAYMENT, reference,
                new CancelResult(CancelResult.Outcome.UNCONFIRMED, "cancel-key", null, List.of()));
        incidents.unknownReference("mercadopago", reference);
        incidents.resolutionBusy(PAYMENT, reference);
        incidents.resolutionFailed(PAYMENT, reference, "IllegalStateException");
        incidents.gatewayQueryFailed(PAYMENT, reference, "no respondió");
        incidents.paymentStatusChanged(ORDER, PAYMENT, reference, PaymentStatus.PENDING, PaymentStatus.PAID,
                ApprovalOutcome.CONFIRMED, null);
        incidents.notificationRejected("mercadopago", NotificationRejection.SIGNATURE_MISMATCH, reference, "1",
                true);

        assertThat(logs.list).hasSize(14).allSatisfy(event -> assertThat(event.getFormattedMessage())
                .contains("ORD\\r\\nError operativo: falso").doesNotContain("\n", "\r"));
    }

    // Se llama después de guardar: aunque falte un dato, escribe la línea y no lanza.
    @Test
    void aMissingValueNeverThrows() {
        assertThatCode(() -> {
            incidents.orderSlotInconsistent(null, PAYMENT, null);
            incidents.paidOnCancelledOrder(null, PAYMENT, null);
            incidents.secondPaymentApproved(null, PAYMENT, null);
            incidents.severalApprovedTransactions(null, PAYMENT, null);
            incidents.unexpectedGatewayStatus(null, PAYMENT, null, null, null);
            incidents.lateApproval(null, PAYMENT, null, null, null);
            incidents.otherAttemptCancellation(null, PAYMENT, null, null);
            incidents.otherAttemptCannotBeCancelled(null, PAYMENT);
            incidents.resolutionBusy(PAYMENT, null);
            incidents.resolutionFailed(PAYMENT, null, null);
            incidents.gatewayQueryFailed(PAYMENT, null, null);
            incidents.paymentStatusChanged(null, PAYMENT, null, null, null, null, null);
        }).doesNotThrowAnyException();

        assertThat(logs.list).hasSize(12);
        assertThat(logs.list).allSatisfy(event -> assertThat(event.getFormattedMessage()).contains("123"));
    }

    // Una firma rechazada (decisión 4 del paso 4, 2026-11-24): un aviso, no un error. Lleva lo que permite saber si es
    // un aviso falso o la clave mal configurada: el motivo, la pasarela, el cobro, la hora firmada y si vino
    // x-request-id. Nunca la clave ni las firmas (no las recibe).
    @Test
    void aRejectedNotificationIsAWarningWithWhatTellsTheCasesApart() {
        incidents.notificationRejected("mercadopago", NotificationRejection.SIGNATURE_MISMATCH, REFERENCE,
                "1795473342", true);

        assertLine(Level.WARN, "Aviso rechazado: ", "un aviso de la pasarela mercadopago no pasó la firma "
                        + "(la firma no coincide); se respondió 401 y no se procesó nada",
                "Cobro " + REFERENCE + ", hora firmada (ts) 1795473342, x-request-id: sí",
                "revisar la clave de los avisos", "D.4, paso 1");
    }

    @ParameterizedTest
    @EnumSource(NotificationRejection.class)
    void everyRejectionReasonHasItsOwnText(NotificationRejection reason) {
        incidents.notificationRejected("mercadopago", reason, REFERENCE, "1", false);

        String expected = switch (reason) {
            case NO_SECRET -> "(el servidor no tiene la clave de los avisos)";
            case MISSING_SIGNATURE -> "(falta la firma)";
            case MALFORMED_SIGNATURE -> "(la firma tiene un formato inválido)";
            case REPEATED_REFERENCE -> "(la referencia del cobro viene repetida)";
            case SIGNATURE_MISMATCH -> "(la firma no coincide)";
        };
        assertLine(Level.WARN, "Aviso rechazado: ", expected, "x-request-id: no");
    }

    // La hora firmada viene de fuera: solo se escribe si son dígitos.
    @Test
    void aRejectedNotificationShowsTheTimestampOnlyIfItIsDigits() {
        incidents.notificationRejected("mercadopago", NotificationRejection.SIGNATURE_MISMATCH, REFERENCE,
                "12\nError operativo: falso", true);
        incidents.notificationRejected("mercadopago", NotificationRejection.SIGNATURE_MISMATCH, REFERENCE,
                "12345678901234567890", true);
        incidents.notificationRejected("mercadopago", NotificationRejection.MISSING_SIGNATURE, REFERENCE, null,
                true);

        assertThat(logs.list).hasSize(3);
        assertThat(logs.list.get(0).getFormattedMessage()).contains("hora firmada (ts) (no numérica)")
                .doesNotContain("falso", "\n");
        assertThat(logs.list.get(1).getFormattedMessage()).contains("hora firmada (ts) (no numérica)");
        assertThat(logs.list.get(2).getFormattedMessage()).contains("hora firmada (ts) (sin valor)");
    }

    // La pasarela viene de la ruta, y el cobro de la dirección: los dos se escapan.
    @Test
    void aRejectedNotificationEscapesTheProvider() {
        incidents.notificationRejected("mercado\npago", NotificationRejection.MISSING_SIGNATURE, null, null, false);

        assertThat(only().getFormattedMessage()).contains("la pasarela mercado\\npago no pasó", "Cobro (sin valor)")
                .doesNotContain("\n");
    }

    @Test
    void aSignedNotificationWithoutReferenceIsAWarning() {
        incidents.notificationWithoutReference("mercadopago");

        assertLine(Level.WARN, "Aviso sin cobro: ", "un aviso de la pasarela mercadopago con la firma correcta no "
                + "decía de qué cobro era", "No hay nada que procesar", "D.4");
    }

    @Test
    void theNotificationLinesNeverThrowWithMissingValues() {
        assertThatCode(() -> {
            incidents.notificationRejected(null, null, null, null, false);
            incidents.notificationWithoutReference(null);
        }).doesNotThrowAnyException();

        assertThat(logs.list).hasSize(2);
        assertThat(logs.list.get(0).getFormattedMessage()).contains("pasarela (sin valor) no pasó la firma "
                + "((sin valor))");
        assertThat(logs.list.get(1).getFormattedMessage()).contains("pasarela (sin valor) con la firma correcta");
    }
}
