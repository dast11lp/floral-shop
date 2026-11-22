package com.floralshop.backend.payment.infra.adapter.out.mercadopago;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.GatewayStatus.Outcome;

import tools.jackson.databind.JsonNode;

// Traduce una order de Mercado Pago (la respuesta de GET /v1/orders/{id}) a un GatewayStatus.
// Aquí viven D.4 (paso 4), A.18, A.20, A.22 y los formatos (ADR 0016, F, "El adaptador de la pasarela").
// Java puro: no sabe de HTTP. Quien llama ya comprobó que es un 200 en JSON con el mismo id.
// Dentro de esa respuesta, nada lanza una excepción: un campo que falta o viene con otro tipo da UNRECOGNIZED o
// enciende la marca de A.22 (punto 2). Por eso se lee como árbol JSON y no con records.
class MercadoPagoOrderTranslator {

    private final Clock clock;

    MercadoPagoOrderTranslator(Clock clock) {
        this.clock = clock;
    }

    // El resultado y, si hay algo que contar en el log (un caso no reconocido o la marca de A.22), por qué.
    // problem habla el vocabulario de Mercado Pago: no sale del adaptador.
    record Translation(GatewayStatus status, String problem) {
    }

    Translation translate(JsonNode order) {
        JsonNode statusNode = order.get("status");
        JsonNode detailNode = order.get("status_detail");
        String status = stringOrNull(statusNode);
        String detail = stringOrNull(detailNode);

        if (status == null) {
            return unrecognized(statusNode, detailNode, "el estado falta o no es texto");
        }
        if (!GatewayStatus.isProviderValue(status)) {
            return unrecognized(statusNode, detailNode, "el estado no cumple el formato");
        }
        if (isAbsent(detailNode)) {
            // Mercado Pago no envía el detalle de una order recién creada (ADR 0016, H). Es la única excepción.
            return "created".equals(status)
                    ? known(Outcome.UNCHANGED, status, null)
                    : unrecognized(statusNode, detailNode, "falta el detalle");
        }
        if (detail == null) {
            return unrecognized(statusNode, detailNode, "el detalle no es texto");
        }
        if (!GatewayStatus.isProviderValue(detail)) {
            return unrecognized(statusNode, detailNode, "el detalle no cumple el formato");
        }

        return switch (status + "/" + detail) {
            case "processed/accredited" -> approved(order, status, detail);
            case "canceled/canceled" -> known(Outcome.CANCELLED, status, detail);
            case "canceled/expired" -> known(Outcome.EXPIRED, status, detail);
            case "refunded/refunded" -> known(Outcome.REFUNDED, status, detail);
            case "created/created",
                 "processing/in_process", "processing/pending_review_manual", // A.2
                 "action_required/waiting_retry" -> known(Outcome.UNCHANGED, status, detail); // A.19
            case "failed/expired" -> failedExpired(order, statusNode, detailNode);
            default -> "failed".equals(status)
                    ? known(Outcome.UNCHANGED, status, detail) // A.20: failed sin cierre confirmado
                    : unrecognized(statusNode, detailNode, "par de estado y detalle no reconocido");
        };
    }

    // A.22: la marca se enciende si las transacciones processed no son exactamente una, si la suma de sus
    // paid_amount supera el total_amount de la order, o si falta alguno de esos montos o no se puede leer.
    // Se suma paid_amount y no amount: una transacción rechazada también trae amount (ADR 0016, H).
    // Con la marca, el pago queda PAID igual; la marca solo pide un error operativo y una alerta.
    private Translation approved(JsonNode order, String status, String detail) {
        String problem = approvedTransactionsProblem(order);
        return new Translation(new GatewayStatus(Outcome.APPROVED, status, detail, problem != null), problem);
    }

    private static String approvedTransactionsProblem(JsonNode order) {
        Optional<List<JsonNode>> transactions = transactions(order);
        if (transactions.isEmpty()) {
            return "las transacciones faltan o no se pueden leer";
        }
        List<JsonNode> processed = new ArrayList<>();
        for (JsonNode transaction : transactions.get()) {
            if (!transaction.isObject()) {
                return "una transacción no se puede leer";
            }
            if ("processed".equals(stringOrNull(transaction.get("status")))) {
                processed.add(transaction);
            }
        }
        if (processed.size() != 1) {
            return processed.size() + " transacciones processed (se espera exactamente una)";
        }
        BigDecimal paid = BigDecimal.ZERO;
        for (JsonNode transaction : processed) {
            BigDecimal amount = amount(transaction.get("paid_amount"));
            if (amount == null) {
                return "paid_amount falta o no se puede leer";
            }
            paid = paid.add(amount);
        }
        BigDecimal total = amount(order.get("total_amount"));
        if (total == null) {
            return "total_amount falta o no se puede leer";
        }
        if (paid.compareTo(total) > 0) {
            return "la suma de paid_amount supera total_amount";
        }
        return null;
    }

    // A.18: failed / expired cierra el intento solo si (2) ya pasó el vencimiento según los datos de la order y
    // (3) ninguna transacción está aprobada, en proceso o con un valor no reconocido.
    // Si una transacción no es failed: no reconocido. Si todas lo son pero no venció: A.20 (sin cambio).
    // Si las fechas faltan o no se pueden leer: no reconocido, porque no saber no es lo mismo que "no venció".
    private Translation failedExpired(JsonNode order, JsonNode statusNode, JsonNode detailNode) {
        Optional<List<JsonNode>> transactions = transactions(order);
        if (transactions.isEmpty()) {
            return unrecognized(statusNode, detailNode, "failed/expired con transacciones que faltan o no se pueden leer");
        }
        for (JsonNode transaction : transactions.get()) {
            if (!transaction.isObject() || !"failed".equals(stringOrNull(transaction.get("status")))) {
                return unrecognized(statusNode, detailNode, "failed/expired con una transacción que no es failed");
            }
        }
        Optional<Instant> expiresAt = expiresAt(order);
        if (expiresAt.isEmpty()) {
            return unrecognized(statusNode, detailNode,
                    "failed/expired sin created_date o expiration_time legibles");
        }
        // Sin margen: "ya pasó" es ahora igual o después del vencimiento (F, punto 4).
        boolean expired = !clock.instant().isBefore(expiresAt.get());
        return known(expired ? Outcome.EXPIRED : Outcome.UNCHANGED, "failed", "expired");
    }

    // created_date (ISO con zona, por ejemplo 2026-11-22T19:27:22.047Z) más expiration_time (duración ISO, PT15M).
    // Una duración cero o negativa no tiene sentido: se trata como ilegible, porque daría "ya venció" al instante.
    private static Optional<Instant> expiresAt(JsonNode order) {
        String created = stringOrNull(order.get("created_date"));
        String expiration = stringOrNull(order.get("expiration_time"));
        if (created == null || expiration == null) {
            return Optional.empty();
        }
        try {
            Duration duration = Duration.parse(expiration);
            if (duration.isNegative() || duration.isZero()) {
                return Optional.empty();
            }
            return Optional.of(OffsetDateTime.parse(created).toInstant().plus(duration));
        } catch (DateTimeException | ArithmeticException unreadable) {
            return Optional.empty();
        }
    }

    // transactions.payments: una lista vacía es "no hay ninguna". Si falta o tiene otra forma, no se puede leer:
    // puede ser un cambio de formato, no "ninguna".
    private static Optional<List<JsonNode>> transactions(JsonNode order) {
        JsonNode transactions = order.get("transactions");
        if (transactions == null || !transactions.isObject()) {
            return Optional.empty();
        }
        JsonNode payments = transactions.get("payments");
        if (payments == null || !payments.isArray()) {
            return Optional.empty();
        }
        return Optional.of(List.copyOf(payments.values()));
    }

    // Un monto en texto ("98000" o "98000.00") o como número JSON. Negativo o cualquier otra cosa: ilegible.
    // También es ilegible si tiene más de 15 dígitos enteros o más de 4 decimales. Sin ese límite, un valor como
    // "1e99999999" se lee sin problema, pero sumarlo obliga a BigDecimal a escribir millones de dígitos y la
    // consulta no termina nunca (comprobado el 2026-11-22).
    private static final int MAX_AMOUNT_INTEGER_DIGITS = 15;
    private static final int MAX_AMOUNT_DECIMALS = 4;

    private static BigDecimal amount(JsonNode node) {
        BigDecimal value;
        if (node == null) {
            return null;
        } else if (node.isString()) {
            try {
                value = new BigDecimal(node.stringValue());
            } catch (NumberFormatException unreadable) {
                return null;
            }
        } else if (node.isNumber()) {
            try {
                value = node.decimalValue();
            } catch (RuntimeException unreadable) {
                // Un número leído como double infinito o NaN no se puede pasar a BigDecimal.
                return null;
            }
        } else {
            return null;
        }
        // precision - scale es la cantidad de dígitos enteros. Se calcula sin escribir el número.
        boolean inRange = value.signum() >= 0
                && value.scale() <= MAX_AMOUNT_DECIMALS
                && (long) value.precision() - value.scale() <= MAX_AMOUNT_INTEGER_DIGITS;
        return inRange ? value : null;
    }

    private static Translation known(Outcome outcome, String status, String detail) {
        return new Translation(GatewayStatus.of(outcome, status, detail), null);
    }

    // Lo que llegó, tal cual, para el error operativo: el texto si es texto; si es otro tipo, su JSON.
    private static Translation unrecognized(JsonNode statusNode, JsonNode detailNode, String problem) {
        return new Translation(GatewayStatus.unrecognized(raw(statusNode), raw(detailNode)), problem);
    }

    private static String raw(JsonNode node) {
        if (isAbsent(node)) {
            return null;
        }
        return node.isString() ? node.stringValue() : node.toString();
    }

    private static boolean isAbsent(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode();
    }

    private static String stringOrNull(JsonNode node) {
        return node != null && node.isString() ? node.stringValue() : null;
    }
}
