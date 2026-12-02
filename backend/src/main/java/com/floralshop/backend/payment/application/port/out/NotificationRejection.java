package com.floralshop.backend.payment.application.port.out;

// Por qué se rechazó la firma de un aviso de una pasarela (ADR 0016, D.4, paso 1; decisión 4 del paso 4, 2026-11-24).
// Es una lista cerrada, para que la línea del log diga siempre lo mismo para lo mismo y, más adelante, P11 pueda
// contar cada motivo. En todos se responde 401 y no se procesa nada.
public enum NotificationRejection {

    // El servidor no tiene la clave de los avisos de esa pasarela: no se puede comprobar ninguna firma.
    NO_SECRET,

    // El aviso no trae la firma.
    MISSING_SIGNATURE,

    // La firma, o algo de lo que se firma, no tiene la forma esperada: un encabezado roto o repetido, sin la hora o
    // sin el código de la firma.
    MALFORMED_SIGNATURE,

    // La referencia del cobro viene más de una vez: no se sabe cuál es la firmada.
    REPEATED_REFERENCE,

    // La firma tiene buena forma pero no coincide. Si se repite con avisos reales, la clave está mal configurada.
    SIGNATURE_MISMATCH
}
