package com.floralshop.backend.payment.infra.adapter.out.log;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ApprovalOutcome;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ClosureOutcome;
import com.floralshop.backend.payment.application.port.out.CancelResult;
import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.NotificationRejection;
import com.floralshop.backend.payment.application.port.out.PaymentIncidents;
import com.floralshop.backend.payment.domain.model.PaymentStatus;
import com.floralshop.backend.payment.infra.log.LogSafe;

// Adaptador de salida: escribe los errores operativos de los pagos en el log (ADR 0016, F, "El paso 3", decisión 1).
// - "Error operativo [alerta]:" marca los que piden una alerta; P11 los mandará por otra vía. "Error operativo:" los
//   que solo piden revisión. Los avisos y las cancelaciones que salieron bien no son errores.
// - Las referencias de cobro y los valores de la pasarela pasan por LogSafe: vienen de fuera, y uno raro no puede
//   partir ni esconder una línea del log. Los códigos de error de CancelResult ya llegan escapados.
// - Nunca lanza: se llama después de guardar, y un fallo al escribir no puede cambiar lo que ya pasó. Un dato que
//   falta se ve como "(sin valor)".
@Component
class LogPaymentIncidents implements PaymentIncidents {

    private static final Logger log = LoggerFactory.getLogger(LogPaymentIncidents.class);

    private static final String ALERT = "Error operativo [alerta]: ";
    private static final String ERROR = "Error operativo: ";

    @Override
    public void orderSlotInconsistent(UUID orderCode, long paymentId, String providerReference) {
        log.error(ERROR + "el pedido {} está pendiente de pago con la marca de sin franja (ADR 0016, D.10). No se "
                        + "guardó el pago {} (cobro {}): se reintentará. Revisar juntos el estado, no_slot_since "
                        + "y los cupos de la franja.",
                orderCode, paymentId, LogSafe.text(providerReference));
    }

    @Override
    public void paidOnCancelledOrder(UUID orderCode, long paymentId, String providerReference) {
        log.error(ALERT + "se aprobó el pago {} (cobro {}) del pedido {}, que ya estaba cancelado (ADR 0016, A.21). "
                        + "El pago quedó PAID y el pedido sigue cancelado: la florista decide si entrega o devuelve.",
                paymentId, LogSafe.text(providerReference), orderCode);
    }

    @Override
    public void secondPaymentApproved(UUID orderCode, long paymentId, String providerReference) {
        log.error(ALERT + "se aprobó el pago {} (cobro {}) del pedido {}, que ya estaba pagado por otro pago "
                        + "(ADR 0016, A.22). Posible cobro doble: la florista gestiona la devolución.",
                paymentId, LogSafe.text(providerReference), orderCode);
    }

    @Override
    public void severalApprovedTransactions(UUID orderCode, long paymentId, String providerReference) {
        log.error(ALERT + "el cobro {} del pago {} (pedido {}) se aprobó con transacciones que no cuadran: más de una "
                        + "aprobada, ninguna, o montos que faltan o suman de más (ADR 0016, A.22). El pago quedó PAID; "
                        + "revisar el cobro con la pasarela.",
                LogSafe.text(providerReference), paymentId, orderCode);
    }

    @Override
    public void unexpectedGatewayStatus(UUID orderCode, long paymentId, String providerReference, PaymentStatus ours,
                                        GatewayStatus received) {
        String outcome = received == null ? LogSafe.text(null) : String.valueOf(received.outcome());
        String status = received == null ? LogSafe.text(null) : LogSafe.text(received.providerStatus());
        String detail = received == null ? LogSafe.text(null) : LogSafe.text(received.providerStatusDetail());
        log.error(ALERT + "el cobro {} del pago {} (pedido {}) respondió algo inesperado para un pago {}: resultado {} "
                        + "(estado: {}, detalle: {}). No se cambió nada (ADR 0016, D.4).",
                LogSafe.text(providerReference), paymentId, orderCode, ours, outcome, status, detail);
    }

    @Override
    public void lateApproval(UUID orderCode, long paymentId, String providerReference, PaymentStatus previous,
                             ApprovalOutcome orderOutcome) {
        log.warn("Aprobación tardía (ADR 0016, A.21): el pago {} del pedido {} (cobro {}) estaba {} y la pasarela lo "
                        + "aprobó después. El pago pasó a PAID; el pedido: {}.",
                paymentId, orderCode, LogSafe.text(providerReference), previous, describe(orderOutcome));
    }

    @Override
    public void otherAttemptCancellation(UUID orderCode, long otherPaymentId, String otherProviderReference,
                                         CancelResult result) {
        if (result == null) {
            log.error(ERROR + "cancelación del otro intento (pedida por: A.21, al aprobarse otro intento): pedido {}, pago {}, "
                            + "cobro {}: sin resultado. El intento se resuelve por su cuenta.",
                    orderCode, otherPaymentId, LogSafe.text(otherProviderReference));
            return;
        }
        String httpStatus = result.httpStatus() == null ? "sin respuesta" : "HTTP " + result.httpStatus();
        if (result.outcome() == CancelResult.Outcome.CANCELLED
                || result.outcome() == CancelResult.Outcome.ALREADY_CLOSED) {
            log.info("Cancelación del otro intento (pedida por: A.21, al aprobarse otro intento): pedido {}, pago {}, cobro {}, "
                            + "llave {}: {} ({}).",
                    orderCode, otherPaymentId, LogSafe.text(otherProviderReference),
                    LogSafe.text(result.idempotencyKey()), result.outcome(), httpStatus);
        } else {
            log.error(ERROR + "cancelación del otro intento (pedida por: A.21, al aprobarse otro intento): pedido {}, pago {}, "
                            + "cobro {}, llave {}: {} ({}, códigos {}). El intento se resuelve por su cuenta.",
                    orderCode, otherPaymentId, LogSafe.text(otherProviderReference),
                    LogSafe.text(result.idempotencyKey()), result.outcome(), httpStatus, result.errorCodes());
        }
    }

    @Override
    public void otherAttemptCannotBeCancelled(UUID orderCode, long otherPaymentId) {
        log.error(ERROR + "el pedido {} tiene otro intento abierto, el pago {}, sin referencia de cobro: no se puede "
                        + "cancelar (ADR 0016, A.21 y D.3). Pasado el plazo de gracia, lo cierra el job o el inicio de "
                        + "otro pago.",
                orderCode, otherPaymentId);
    }

    @Override
    public void unknownReference(String provider, String providerReference) {
        log.info("Aviso de un cobro desconocido: el cobro {} (pasarela {}) no es de ningún pago nuestro. No se "
                        + "consultó ni se creó nada (ADR 0016, D.4).",
                LogSafe.text(providerReference), LogSafe.text(provider));
    }

    @Override
    public void resolutionBusy(long paymentId, String providerReference) {
        log.warn("Aviso: el pago {} (cobro {}) estaba ocupado por otro proceso. No se cambió nada; se reintentará "
                        + "(ADR 0016, D.4).",
                paymentId, LogSafe.text(providerReference));
    }

    @Override
    public void resolutionFailed(long paymentId, String providerReference, String cause) {
        log.error(ERROR + "el pago {} (cobro {}) no se pudo resolver ({}). No se cambió nada; se reintentará. "
                        + "Revisar el pago y su pedido (ADR 0016, D.4).",
                paymentId, LogSafe.text(providerReference), LogSafe.text(cause));
    }

    // El texto ya viene escapado por el adaptador de la pasarela: pasarlo otra vez por LogSafe duplicaría las barras y
    // escaparía las tildes del español. Igual se cortan los saltos de línea, para que nada parta la línea.
    @Override
    public void gatewayQueryFailed(long paymentId, String providerReference, String failure) {
        String shown = failure == null ? LogSafe.text(null) : failure.replace("\r", "\\r").replace("\n", "\\n");
        log.error(ERROR + "la consulta del cobro {} del pago {} falló: {}. No se cambió nada; se reintentará "
                        + "(ADR 0016, D.4).",
                LogSafe.text(providerReference), paymentId, shown);
    }

    @Override
    public void paymentStatusChanged(UUID orderCode, long paymentId, String providerReference, PaymentStatus before,
                                     PaymentStatus after, ApprovalOutcome orderApproval,
                                     ClosureOutcome orderClosure) {
        log.info("Pago resuelto: el pago {} (cobro {}) del pedido {} pasó de {} a {}; el pedido: {}. Los avisos al "
                        + "cliente y a la florista quedan para P11 (ADR 0016, D.4, paso 6).",
                paymentId, LogSafe.text(providerReference), orderCode, before, after,
                describe(orderApproval, orderClosure));
    }

    // Todo lo que llega aquí viene del aviso, o sea de fuera: la pasarela (de la ruta) y la referencia pasan por
    // LogSafe, y la hora firmada solo se muestra si son dígitos.
    @Override
    public void notificationRejected(String provider, NotificationRejection reason, String providerReference,
                                     String timestamp, boolean requestIdPresent) {
        log.warn("Aviso rechazado: un aviso de la pasarela {} no pasó la firma ({}); se respondió 401 y no se "
                        + "procesó nada. Cobro {}, hora firmada (ts) {}, x-request-id: {}. Si se repite con avisos "
                        + "reales, revisar la clave de los avisos (ADR 0016, D.4, paso 1).",
                LogSafe.text(provider), describe(reason), LogSafe.text(providerReference), digitsOnly(timestamp),
                requestIdPresent ? "sí" : "no");
    }

    @Override
    public void notificationWithoutReference(String provider) {
        log.warn("Aviso sin cobro: un aviso de la pasarela {} con la firma correcta no decía de qué cobro era. No hay "
                        + "nada que procesar (ADR 0016, D.4).",
                LogSafe.text(provider));
    }

    private static String describe(NotificationRejection reason) {
        if (reason == null) {
            return LogSafe.text(null);
        }
        return switch (reason) {
            case NO_SECRET -> "el servidor no tiene la clave de los avisos";
            case MISSING_SIGNATURE -> "falta la firma";
            case MALFORMED_SIGNATURE -> "la firma tiene un formato inválido";
            case REPEATED_REFERENCE -> "la referencia del cobro viene repetida";
            case SIGNATURE_MISMATCH -> "la firma no coincide";
        };
    }

    // Hasta 19 dígitos (lo que cabe en un long); cualquier otra cosa no se escribe.
    private static String digitsOnly(String value) {
        if (value == null) {
            return LogSafe.text(null);
        }
        return value.matches("\\d{1,19}") ? value : "(no numérica)";
    }

    // Qué pasó con el pedido en un cambio del pago: por la aprobación, por el cierre, o nada (un reembolso).
    private static String describe(ApprovalOutcome approval, ClosureOutcome closure) {
        if (approval != null) {
            return describe(approval);
        }
        if (closure == ClosureOutcome.CANCELLED) {
            return "quedó CANCELLED (A.16)";
        }
        return "no cambió";
    }

    private static String describe(ApprovalOutcome outcome) {
        if (outcome == null) {
            return LogSafe.text(null);
        }
        return switch (outcome) {
            case CONFIRMED -> "quedó CONFIRMED";
            case PAID_WITHOUT_SLOT -> "quedó PAID_WITHOUT_SLOT";
            case ALREADY_PAID -> "ya estaba pagado y no cambió (ver A.22)";
            case ORDER_CANCELLED -> "ya estaba cancelado y no cambió (ver A.21)";
            case SLOT_INCONSISTENT -> "datos inconsistentes, no cambió (ver D.10)";
        };
    }
}
