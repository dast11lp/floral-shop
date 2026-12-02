package com.floralshop.backend.payment.infra.adapter.in.mercadopago;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

import com.floralshop.backend.payment.application.port.out.NotificationRejection;
import com.floralshop.backend.payment.infra.adapter.in.web.IncomingNotification;
import com.floralshop.backend.payment.infra.adapter.in.web.NotificationVerification;
import com.floralshop.backend.payment.infra.adapter.in.web.NotificationVerifier;
import com.floralshop.backend.payment.infra.adapter.out.mercadopago.MercadoPagoProperties;

// La firma de los avisos de Mercado Pago (ADR 0016, D.4, paso 1; H, V8; decisiones 1 y 2 del paso 4, 2026-11-24).
// Lo que se comprobó en el sandbox el 2026-11-23 con avisos reales (V8):
// - El encabezado x-signature trae "ts=<hora en segundos>,v1=<firma en hexadecimal>".
// - Lo firmado es "id:<data.id>;request-id:<x-request-id>;ts:<ts>;", con HMAC-SHA256 y la clave del panel.
// - El id va EN MINÚSCULAS: el id real de una order viene en mayúsculas, y la firma solo coincide con su versión en
//   minúsculas. Con Locale.ROOT, para que no dependa del idioma del servidor (en turco, la I sería una i sin punto).
// - Si un valor no viene en el aviso, se quita de lo firmado (regla documentada de Mercado Pago; no visto en el
//   sandbox, donde los tres vinieron siempre).
// El id sale solo del parámetro data.id de la dirección. El cuerpo no se lee: Mercado Pago no lo firma. La hora no se
// limita (D.4: no se sabe si Mercado Pago la renueva al reenviar; pendiente 67).
// Vive en un paquete de entrada propio: comprueba quién llama, que es trabajo de la puerta. La clave la lee de la
// configuración de Mercado Pago, la misma del adaptador que llama a su API.
@Component
class MercadoPagoNotificationVerifier implements NotificationVerifier {

    private static final String ALGORITHM = "HmacSHA256";
    private static final Pattern HEX_SHA256 = Pattern.compile("[0-9a-fA-F]{64}");

    private final MercadoPagoProperties properties;

    MercadoPagoNotificationVerifier(MercadoPagoProperties properties) {
        this.properties = properties;
    }

    @Override
    public String provider() {
        return MercadoPagoProperties.PROVIDER;
    }

    @Override
    public NotificationVerification verify(IncomingNotification notification) {
        List<String> ids = notification.queryParam("data.id");
        List<String> requestIds = notification.header("x-request-id");
        List<String> signatures = notification.header("x-signature");

        String id = ids.isEmpty() ? null : blankToNull(ids.get(0));
        String requestId = requestIds.isEmpty() ? null : blankToNull(requestIds.get(0));
        boolean requestIdPresent = requestId != null;
        Map<String, String> parts = signatures.size() == 1 ? parse(signatures.get(0)) : null;
        String ts = parts == null ? null : blankToNull(parts.get("ts"));

        if (!properties.hasWebhookSecret()) {
            return reject(NotificationRejection.NO_SECRET, id, ts, requestIdPresent);
        }
        boolean noSignature = signatures.isEmpty() || signatures.size() == 1 && signatures.get(0).isBlank();
        if (noSignature) {
            return reject(NotificationRejection.MISSING_SIGNATURE, id, ts, requestIdPresent);
        }
        if (ids.size() > 1) {
            return reject(NotificationRejection.REPEATED_REFERENCE, id, ts, requestIdPresent);
        }
        String v1 = parts == null ? null : parts.get("v1");
        if (parts == null || requestIds.size() > 1 || ts == null || v1 == null || !HEX_SHA256.matcher(v1).matches()) {
            return reject(NotificationRejection.MALFORMED_SIGNATURE, id, ts, requestIdPresent);
        }

        byte[] expected = sign(manifest(id, requestId, ts));
        if (!MessageDigest.isEqual(expected, HexFormat.of().parseHex(v1))) {
            return reject(NotificationRejection.SIGNATURE_MISMATCH, id, ts, requestIdPresent);
        }
        return id == null
                ? new NotificationVerification.AcceptedWithoutReference()
                : new NotificationVerification.Accepted(id);
    }

    // Lo firmado, con solo las partes que vinieron. El id, en minúsculas solo aquí; a quien llama le llega tal cual.
    private static String manifest(String id, String requestId, String ts) {
        StringBuilder text = new StringBuilder();
        if (id != null) {
            text.append("id:").append(id.toLowerCase(Locale.ROOT)).append(';');
        }
        if (requestId != null) {
            text.append("request-id:").append(requestId).append(';');
        }
        return text.append("ts:").append(ts).append(';').toString();
    }

    private byte[] sign(String manifest) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(properties.webhookSecret().getBytes(StandardCharsets.UTF_8), ALGORITHM));
            return mac.doFinal(manifest.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            // HmacSHA256 viene con toda JVM y la clave no está vacía: no debería pasar.
            throw new IllegalStateException("No se pudo calcular la firma HMAC-SHA256", ex);
        }
    }

    // "ts=...,v1=..." en un mapa. null si tiene una parte sin "=" o una parte repetida. Las partes vacías (una coma de
    // más) y las desconocidas se ignoran.
    private static Map<String, String> parse(String header) {
        Map<String, String> parts = new HashMap<>();
        for (String part : header.split(",")) {
            String trimmed = part.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            int equals = trimmed.indexOf('=');
            if (equals <= 0) {
                return null;
            }
            String key = trimmed.substring(0, equals).strip();
            String value = trimmed.substring(equals + 1).strip();
            if (parts.putIfAbsent(key, value) != null) {
                return null;
            }
        }
        return parts;
    }

    private static NotificationVerification reject(NotificationRejection reason, String id, String ts,
                                                   boolean requestIdPresent) {
        return new NotificationVerification.Rejected(reason, id, ts, requestIdPresent);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
