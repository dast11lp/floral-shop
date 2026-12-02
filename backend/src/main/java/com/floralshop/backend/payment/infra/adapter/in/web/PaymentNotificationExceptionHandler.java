package com.floralshop.backend.payment.infra.adapter.in.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

// Los errores de la recepción de avisos (ADR 0016, D.4; F, "El paso 4", decisión 5, opción A ajustada; tanda 2).
// - Lo que falla por dentro (la base sin conexión, un error de programación) → 503 sin cuerpo, para que la pasarela
//   reintente, y una línea ERROR con el error completo. Es un error técnico, como los del manejador global, y no una
//   línea de negocio: no pasa por PaymentIncidents.
// - Los errores de quien llama (las excepciones de Spring que traen su 4xx) conservan su estado, sin cuerpo y sin
//   línea: un 503 mentiría y llenaría el log de errores.
// Salvo un error de programación del propio verificador o de la línea que anota el rechazo (las dos cosas corren antes
// de saber si la firma pasa), llegar al 503 exige pasar antes la firma: un aviso falso no puede llenar el log de
// errores.
// Va antes que el manejador global (que respondería 500 con cuerpo) y solo cubre la recepción de avisos. Sin el
// @Order hoy también iría antes, pero solo por el orden en que Spring encuentra las clases: no se depende de eso.
@RestControllerAdvice(assignableTypes = PaymentNotificationController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class PaymentNotificationExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(PaymentNotificationExceptionHandler.class);

    @ExceptionHandler(Exception.class)
    ResponseEntity<Void> handle(Exception ex) {
        if (ex instanceof ErrorResponse error && error.getStatusCode().is4xxClientError()) {
            return ResponseEntity.status(error.getStatusCode()).build();
        }
        log.error("Error operativo: falló por dentro el procesamiento de un aviso de pago; se respondió 503 para que "
                + "la pasarela lo reintente (ADR 0016, D.4)", ex);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    }
}
