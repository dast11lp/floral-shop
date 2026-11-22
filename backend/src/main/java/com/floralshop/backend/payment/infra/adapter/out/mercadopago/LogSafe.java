package com.floralshop.backend.payment.infra.adapter.out.mercadopago;

import java.util.List;

// Cómo se escribe en el log un texto que viene de Mercado Pago (ADR 0016, F, "El adaptador de la pasarela", punto 1).
// - Se recorta a 200 caracteres, avisando del largo real: un valor enorme no llena el log.
// - Se escapa todo lo que no sea ASCII imprimible: un salto de línea se ve como \n, y lo demás como una barra,
//   una u y cuatro dígitos hexadecimales (la é se ve como barra-u00e9).
//   Así nadie puede partir una línea del log ni esconder caracteres. La barra invertida se duplica, para que
//   un "\n" escrito por Mercado Pago no se confunda con un salto de línea escapado.
// Afecta SOLO al log: la clasificación usa el valor completo, y nada de esto se guarda.
final class LogSafe {

    static final int MAX_LENGTH = 200;

    private LogSafe() {
    }

    static String text(String value) {
        if (value == null) {
            return "(sin valor)";
        }
        boolean clipped = value.length() > MAX_LENGTH;
        String shown = clipped ? value.substring(0, MAX_LENGTH) : value;
        StringBuilder out = new StringBuilder(shown.length() + 16);
        for (int i = 0; i < shown.length(); i++) {
            char c = shown.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c >= 0x20 && c < 0x7f) {
                        out.append(c);
                    } else {
                        out.append(String.format("\\u%04x", (int) c));
                    }
                }
            }
        }
        if (clipped) {
            out.append("... (recortado; largo real: ").append(value.length()).append(" caracteres)");
        }
        return out.toString();
    }

    // Cada código con el mismo escape. Un código ausente se ve como "(sin valor)".
    static List<String> texts(List<String> values) {
        return values.stream().map(LogSafe::text).toList();
    }
}
