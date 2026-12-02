package com.floralshop.backend.payment.application.port.out;

import java.util.Objects;
import java.util.regex.Pattern;

// Lo que una pasarela necesita para cancelar un cobro que sigue abierto (ADR 0016, A.13, A.21 y P13).
// providerReference: el id del cobro en la pasarela. Sin él no hay nada que cancelar: lo comprueba quien llama.
// orderPublicCode y paymentId: identifican la cancelación en la llave de idempotencia y en el log (F, punto 3).
//   La llave viaja en un encabezado HTTP: el código del pedido solo puede tener letras, números y guiones (hasta
//   64), y el id del pago es positivo. Así ningún carácter raro rompe el encabezado y la llave cabe en los 128
//   caracteres que acepta Mercado Pago (revisión del 2026-11-22).
public record CancelRequest(String providerReference, String orderPublicCode, Long paymentId) {

    private static final Pattern ORDER_CODE = Pattern.compile("[A-Za-z0-9-]{1,64}");

    public CancelRequest {
        if (providerReference == null || providerReference.isBlank()) {
            throw new IllegalArgumentException("La referencia del cobro es obligatoria");
        }
        if (orderPublicCode == null || !ORDER_CODE.matcher(orderPublicCode).matches()) {
            throw new IllegalArgumentException(
                    "El código del pedido es obligatorio y solo puede tener letras, números y guiones (hasta 64)");
        }
        Objects.requireNonNull(paymentId, "El id del pago es obligatorio");
        if (paymentId <= 0) {
            throw new IllegalArgumentException("El id del pago debe ser positivo");
        }
    }
}
