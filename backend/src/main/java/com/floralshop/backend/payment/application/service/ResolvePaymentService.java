package com.floralshop.backend.payment.application.service;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import com.floralshop.backend.ordering.application.service.OrderQueryService;
import com.floralshop.backend.ordering.domain.exception.OrderLockTimeoutException;
import com.floralshop.backend.ordering.domain.exception.OrderNotFoundException;
import com.floralshop.backend.ordering.domain.exception.OrderStatusConflictException;
import com.floralshop.backend.ordering.domain.model.Order;
import com.floralshop.backend.payment.application.port.out.CancelRequest;
import com.floralshop.backend.payment.application.port.out.CancelResult;
import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.GatewayStatus.Outcome;
import com.floralshop.backend.payment.application.port.out.PaymentIncidents;
import com.floralshop.backend.payment.application.port.out.PaymentRepositoryPort;
import com.floralshop.backend.payment.application.service.PaymentResolution.OtherAttempt;
import com.floralshop.backend.payment.domain.exception.PaymentGatewayException;
import com.floralshop.backend.payment.domain.exception.PaymentLockTimeoutException;
import com.floralshop.backend.payment.domain.model.Payment;
import com.floralshop.backend.payment.domain.model.PaymentStatus;

// El coordinador que resuelve un pago cuando la pasarela avisa que su cobro cambió (ADR 0016, D.4; F, "El paso 3",
// tanda 5). No abre una transacción propia: cada paso usa la suya, y las llamadas a la pasarela quedan fuera de todas
// (D.6). No sabe de HTTP: lo usa el aviso (paso 4) y lo podrán usar la conciliación (A.17) y el job (PR 3).
//   1. Busca el pago por la pasarela y la referencia del cobro, sin candado. Si no existe: no consulta ni crea nada.
//   2. Consulta a la pasarela. Si no responde, o responde algo anómalo, no cambia nada: reintentar.
//   3. Un resultado no reconocido no abre la transacción: solo un error operativo, si el pago está PENDING o PAID.
//   4. Con cualquier otro, la transacción corta de la tanda 4 (PaymentResolutionService). Si falla, reintentar.
//   5. Después del commit: la línea del cambio de estado si lo hubo (D.4, paso 6, el punto de P11), los errores
//      operativos de la decisión y la cancelación del otro intento abierto (A.21), que no cambia la respuesta.
// Java puro, sin anotaciones de Spring.
public class ResolvePaymentService {

    // Qué pasó, para que quien llama decida qué responder (el aviso: 200, 200 y 503).
    public enum Result {
        // Se procesó: se guardó lo que correspondía, o no había nada que guardar.
        PROCESSED,
        // La referencia no es de ningún pago nuestro (D.4, paso 2).
        UNKNOWN_REFERENCE,
        // No se cambió nada y hay que volver a intentarlo.
        RETRY_LATER
    }

    private final PaymentRepositoryPort payments;
    private final PaymentGatewayRegistry gateways;
    private final PaymentResolutionService resolutions;
    private final OrderQueryService orders;
    private final PaymentIncidents incidents;

    public ResolvePaymentService(PaymentRepositoryPort payments, PaymentGatewayRegistry gateways,
                                 PaymentResolutionService resolutions, OrderQueryService orders,
                                 PaymentIncidents incidents) {
        this.payments = Objects.requireNonNull(payments);
        this.gateways = Objects.requireNonNull(gateways);
        this.resolutions = Objects.requireNonNull(resolutions);
        this.orders = Objects.requireNonNull(orders);
        this.incidents = Objects.requireNonNull(incidents);
    }

    public Result process(String provider, String providerReference) {
        Objects.requireNonNull(provider, "La pasarela es obligatoria");
        Objects.requireNonNull(providerReference, "La referencia del cobro es obligatoria");

        // 1. D.4, paso 2. Nunca se crea un pago por un aviso.
        Optional<Payment> found = payments.findByProviderReference(provider, providerReference);
        if (found.isEmpty()) {
            incidents.unknownReference(provider, providerReference);
            return Result.UNKNOWN_REFERENCE;
        }
        Payment payment = found.get();

        // 2. D.4, pasos 3 y 4, fuera de toda transacción. El adaptador armó el texto seguro en la excepción; aquí solo
        //    se pasa al puerto, que lo escribe (decisión 4 de la tanda 5).
        GatewayStatus status;
        try {
            status = gateways.get(payment.provider()).queryStatus(providerReference);
        } catch (PaymentGatewayException ex) {
            incidents.gatewayQueryFailed(payment.id(), providerReference, ex.getMessage());
            return Result.RETRY_LATER;
        }

        // 3. D.4, tabla: no reconocido no cambia nada (A.14, P14).
        if (status.outcome() == Outcome.UNRECOGNIZED) {
            return reportUnrecognized(payment, status);
        }

        // 4. D.4, paso 5. Si la transacción falla, se deshizo entera: no se guardó nada (decisión 3 de la tanda 5).
        PaymentResolution resolution;
        try {
            resolution = resolutions.resolve(payment.id(), payment.orderId(), status);
        } catch (OrderLockTimeoutException | PaymentLockTimeoutException ex) {
            incidents.resolutionBusy(payment.id(), providerReference);
            return Result.RETRY_LATER;
        } catch (IllegalStateException | OrderStatusConflictException | OrderNotFoundException ex) {
            incidents.resolutionFailed(payment.id(), providerReference, ex.getClass().getSimpleName());
            return Result.RETRY_LATER;
        }

        // 5. Después del commit. Primero el cambio de estado, si lo hubo (D.4, paso 6; decisión 5 de la tanda 5), y
        //    después los errores operativos y avisos de la decisión.
        if (resolution.changed()) {
            incidents.paymentStatusChanged(resolution.orderCode(), resolution.paymentId(),
                    resolution.providerReference(), resolution.before(), resolution.after(), resolution.approval(),
                    resolution.closure());
        }
        resolution.reportTo(incidents);
        if (resolution.retryLater()) {
            return Result.RETRY_LATER;
        }
        resolution.otherAttempt().ifPresent(other -> cancel(resolution.orderCode(), other));
        return Result.PROCESSED;
    }

    // El pago se leyó sin candado: su estado puede haber cambiado desde entonces, pero solo decide si se escribe un
    // error operativo; no se guarda nada. Con el pedido que no existe no hay código público que escribir.
    private Result reportUnrecognized(Payment payment, GatewayStatus status) {
        if (payment.status() != PaymentStatus.PENDING && payment.status() != PaymentStatus.PAID) {
            return Result.PROCESSED;
        }
        Order order;
        try {
            order = orders.getById(payment.orderId());
        } catch (OrderNotFoundException ex) {
            incidents.resolutionFailed(payment.id(), payment.providerReference(), ex.getClass().getSimpleName());
            return Result.RETRY_LATER;
        }
        incidents.unexpectedGatewayStatus(order.publicCode(), payment.id(), payment.providerReference(),
                payment.status(), status);
        return Result.PROCESSED;
    }

    // A.21: pedir que se cierre el otro intento abierto, en su propia pasarela. No depende del resultado ni lo
    // reintenta nadie. Cualquier falla, incluso una que no debería pasar (la pasarela ya no está disponible), deja
    // la línea sin resultado y el aviso sigue respondiendo que se procesó: lo guardado no se deshace.
    private void cancel(UUID orderCode, OtherAttempt other) {
        if (!other.hasReference()) {
            incidents.otherAttemptCannotBeCancelled(orderCode, other.paymentId());
            return;
        }
        CancelResult result;
        try {
            result = gateways.get(other.provider()).cancelCheckout(
                    new CancelRequest(other.providerReference(), orderCode.toString(), other.paymentId()));
        } catch (RuntimeException ex) {
            result = null;
        }
        incidents.otherAttemptCancellation(orderCode, other.paymentId(), other.providerReference(), result);
    }
}
