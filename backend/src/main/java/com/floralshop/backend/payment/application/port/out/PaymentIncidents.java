package com.floralshop.backend.payment.application.port.out;

import java.util.UUID;

import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ApprovalOutcome;
import com.floralshop.backend.payment.domain.model.PaymentStatus;

// Puerto de salida: los errores operativos al resolver un pago con lo que informa la pasarela (ADR 0016, F, "El paso 3:
// procesar el aviso", decisión 1, opción A). La capa de aplicación no puede escribir en el log (ArchitectureTest,
// regla 2): avisa por aquí, y el adaptador de infra decide cómo. Hoy los escribe en el log; con P11, otro adaptador
// mandará las alertas sin cambiar la lógica.
// Un método por caso, para que cada uno diga qué pasó sin que quien llama arme el texto.
// Solo llevan el código público del pedido, ids de pagos y referencias de cobros: nunca datos personales.
// Se llaman FUERA de la transacción (después del commit, o después de deshacerla): un rollback no los borra.
// Nunca fallan: escribir un aviso no puede cambiar el resultado de lo que ya se guardó.
public interface PaymentIncidents {

    // D.10: el pedido está PENDING_PAYMENT con la marca de "sin franja" anotada. No se guardó nada: la transacción se
    // deshizo y se reintentará (el aviso responde con un error y la pasarela lo reenvía; la conciliación lo vuelve a
    // intentar en su siguiente pasada). Lo revisa una persona.
    void orderSlotInconsistent(UUID orderCode, long paymentId, String providerReference);

    // A.21: se aprobó un pago con el pedido ya CANCELLED. El pago quedó PAID y el pedido no cambió; la florista decide
    // si entrega o devuelve. Con alerta.
    void paidOnCancelledOrder(UUID orderCode, long paymentId, String providerReference);

    // A.22: otro pago aprobado en un pedido que ya estaba pagado (CONFIRMED o PAID_WITHOUT_SLOT). El pago quedó PAID y
    // el pedido no cambió; la florista gestiona la devolución. Con alerta.
    void secondPaymentApproved(UUID orderCode, long paymentId, String providerReference);

    // A.22: la marca de la pasarela (varias transacciones aprobadas, ninguna, o montos que no cuadran). El pago quedó
    // PAID igual; la florista lo revisa con la pasarela. Con alerta.
    void severalApprovedTransactions(UUID orderCode, long paymentId, String providerReference);

    // D.4: un resultado que no cambia nada pero no debería pasar: no reconocido (A.14, P14), un reembolso de un pago
    // pendiente (provisional hasta P9), o un pago PAID que la pasarela da por cerrado. ours es nuestro estado; received,
    // lo que respondió la pasarela, que se escribe tal cual llegó, recortado y escapado. Con alerta.
    void unexpectedGatewayStatus(UUID orderCode, long paymentId, String providerReference, PaymentStatus ours,
                                 GatewayStatus received);

    // A.21: un intento cerrado (previous: EXPIRED, CANCELLED o FAILED) que la pasarela aprobó después. Queda escrito
    // cómo estaba, porque resolved_at pasa a la hora de la aprobación (decisión del 2026-11-22). orderOutcome es lo que
    // pasó con el pedido. No es un error: es un aviso.
    void lateApproval(UUID orderCode, long paymentId, String providerReference, PaymentStatus previous,
                      ApprovalOutcome orderOutcome);

    // A.21 y F, punto 3: una línea por cada cancelación del otro intento abierto, salga bien o mal. El texto no dice
    // "el aviso": el mismo procesamiento lo usará la conciliación (D.4), así que dice "A.21". Si no se confirmó
    // (no se pudo, o no respondió), es un error operativo: ese intento se resuelve por su cuenta.
    void otherAttemptCancellation(UUID orderCode, long otherPaymentId, String otherProviderReference,
                                  CancelResult result);

    // A.21: el otro intento abierto todavía no tiene referencia (D.3), así que no se puede cancelar. Se resuelve por su
    // cuenta: pasado el plazo de gracia, lo cierra el job o el inicio de otro pago (D.3).
    void otherAttemptCannotBeCancelled(UUID orderCode, long otherPaymentId);
}
