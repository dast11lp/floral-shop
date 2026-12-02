package com.floralshop.backend.payment.application.port.out;

import java.util.List;
import java.util.Objects;

// Lo que respondió la pasarela al pedirle cancelar un cobro (ADR 0016, F, "El adaptador de la pasarela", punto 5).
// El resultado nunca cambia el estado de un pago: eso solo lo hace la consulta (D.2).
// idempotencyKey: la llave que se usó, para la línea de log de cada cancelación (F, punto 3).
// httpStatus: null si no hubo respuesta (tiempo agotado, conexión cortada).
// errorCodes: los códigos de error de la pasarela, ya escapados para el log. Solo sirven para el log.
public record CancelResult(Outcome outcome, String idempotencyKey, Integer httpStatus, List<String> errorCodes) {

    // CANCELLED: la pasarela confirmó la cancelación. Es el único resultado que confirma.
    // ALREADY_CLOSED: ya estaba cerrado (cancelado antes o vencido).
    // NOT_CANCELLABLE: no se puede cancelar (por ejemplo, ya está pagado).
    // UNCONFIRMED: cualquier otra cosa. Quien necesite saber vuelve a consultar (A.13, P13).
    public enum Outcome { CANCELLED, ALREADY_CLOSED, NOT_CANCELLABLE, UNCONFIRMED }

    public CancelResult {
        Objects.requireNonNull(outcome, "El resultado es obligatorio");
        Objects.requireNonNull(idempotencyKey, "La llave es obligatoria");
        errorCodes = errorCodes == null ? List.of() : List.copyOf(errorCodes);
    }

    // Solo CANCELLED confirma que el cobro quedó cancelado.
    public boolean confirmed() {
        return outcome == Outcome.CANCELLED;
    }
}
