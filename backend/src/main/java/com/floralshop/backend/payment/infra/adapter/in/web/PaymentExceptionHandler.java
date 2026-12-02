package com.floralshop.backend.payment.infra.adapter.in.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.floralshop.backend.ordering.domain.exception.OrderNotFoundException;
import com.floralshop.backend.payment.domain.exception.OrderNotPayableException;
import com.floralshop.backend.payment.domain.exception.OrderSlotInconsistentException;
import com.floralshop.backend.payment.domain.exception.PaymentAlreadyInProgressException;
import com.floralshop.backend.payment.domain.exception.PaymentAttemptClosedException;
import com.floralshop.backend.payment.domain.exception.PaymentAttemptsExhaustedException;
import com.floralshop.backend.payment.domain.exception.PaymentGatewayException;
import com.floralshop.backend.payment.domain.exception.PaymentOptionNotAvailableException;
import com.floralshop.backend.payment.domain.exception.PaymentStartingException;

// Traduce a HTTP las excepciones que pueden salir al iniciar un pago.
// 404: el pedido no existe.
// 409: el pedido ya no se puede pagar, ya tiene un pago en curso con otra opción, o otro proceso cerró el
//      intento mientras se esperaba a la pasarela (sin el enlace de pago), el cobro se está creando, o se
//      llegó al tope de intentos. El front lleva al cliente a "Tu pedido", que muestra el estado real.
//      Un pedido con datos inconsistentes (D.10) da el mismo 409, y además deja un error operativo en el log.
// 422: la opción de pago no está disponible.
// 502: la pasarela falló. El detalle técnico va al log; al cliente, un mensaje genérico.
// Cubre solo PaymentController: la recepción de avisos, en el mismo paquete, tiene su propio manejador
// (PaymentNotificationExceptionHandler; ADR 0016, F, "El paso 4", decisión 5).
@RestControllerAdvice(assignableTypes = PaymentController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class PaymentExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(PaymentExceptionHandler.class);

    @ExceptionHandler(OrderNotFoundException.class)
    ProblemDetail handleNotFound(RuntimeException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
    }

    // Más específica que OrderNotPayableException: Spring elige este manejador. El cliente recibe lo mismo que con
    // un pedido que no se puede pagar; además queda un error operativo para revisión manual (ADR 0016, D.10).
    // Sin datos personales: solo el código del pedido.
    @ExceptionHandler(OrderSlotInconsistentException.class)
    ProblemDetail handleSlotInconsistent(OrderSlotInconsistentException ex) {
        log.error("Error operativo: el pedido {} está pendiente de pago con la marca de sin franja (ADR 0016, D.10). "
                + "No se inició el pago. Revisar juntos el estado, no_slot_since y los cupos de la franja.",
                ex.orderCode());
        return handleConflict(ex);
    }

    @ExceptionHandler({OrderNotPayableException.class, PaymentAlreadyInProgressException.class,
            PaymentAttemptClosedException.class, PaymentStartingException.class,
            PaymentAttemptsExhaustedException.class})
    ProblemDetail handleConflict(RuntimeException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
    }

    @ExceptionHandler(PaymentOptionNotAvailableException.class)
    ProblemDetail handleUnprocessable(RuntimeException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, ex.getMessage());
    }

    @ExceptionHandler(PaymentGatewayException.class)
    ProblemDetail handleGateway(PaymentGatewayException ex) {
        log.warn("Falló la pasarela de pago: {}", ex.getMessage());
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY,
                "No se pudo iniciar el pago. Intenta de nuevo en unos minutos.");
    }
}
