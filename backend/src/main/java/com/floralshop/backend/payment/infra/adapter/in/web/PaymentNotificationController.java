package com.floralshop.backend.payment.infra.adapter.in.web;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.floralshop.backend.payment.application.port.out.PaymentIncidents;
import com.floralshop.backend.payment.application.service.ResolvePaymentService;
import com.floralshop.backend.payment.infra.adapter.in.web.NotificationVerification.Accepted;
import com.floralshop.backend.payment.infra.adapter.in.web.NotificationVerification.AcceptedWithoutReference;
import com.floralshop.backend.payment.infra.adapter.in.web.NotificationVerification.Rejected;

import jakarta.servlet.http.HttpServletRequest;

// La recepción común de los avisos de las pasarelas (ADR 0016, D.4; F, "El paso 4", decisión 1, opción C2; tanda 2).
//   1. Busca el verificador de la pasarela por el nombre de la ruta. Si no hay, 404 sin línea: no es un aviso.
//   2. Arma lo que llegó: los encabezados y los parámetros SOLO de la dirección. No usa los parámetros de Spring ni
//      del servidor, que mezclan los de un formulario en el cuerpo: un "data.id" en el cuerpo no va firmado y no debe
//      contar. El cuerpo no se lee (decisión 2). Una dirección mal codificada (un "%zz") → 400 sin línea: Mercado
//      Pago nunca la manda (decisión del 2026-11-24, opción A).
//   3. Firma rechazada → 401 y una línea (decisión 4). Bien firmado sin id → 200 y una línea (decisión 3).
//   4. Bien firmado con id → el coordinador, con "pasarela + referencia" tal cual llegó: procesado o referencia
//      desconocida → 200; reintentar → 503.
// Todas las respuestas, sin cuerpo. Lo que falla por dentro lo responde PaymentNotificationExceptionHandler (503).
@RestController
@RequestMapping("/api/v1")
public class PaymentNotificationController {

    private final Map<String, NotificationVerifier> verifiers;
    private final ResolvePaymentService coordinator;
    private final PaymentIncidents incidents;

    // Spring entrega todos los verificadores que existan: uno por pasarela. Dos de la misma pasarela son un error de
    // programación: la aplicación no arranca.
    public PaymentNotificationController(List<NotificationVerifier> verifiers, ResolvePaymentService coordinator,
                                         PaymentIncidents incidents) {
        Map<String, NotificationVerifier> byProvider = new HashMap<>();
        for (NotificationVerifier verifier : verifiers) {
            if (byProvider.putIfAbsent(verifier.provider(), verifier) != null) {
                throw new IllegalStateException(
                        "Hay dos verificadores de avisos para la pasarela " + verifier.provider());
            }
        }
        this.verifiers = Map.copyOf(byProvider);
        this.coordinator = coordinator;
        this.incidents = incidents;
    }

    @PostMapping("/payment-notifications/{provider}")
    public ResponseEntity<Void> receive(@PathVariable String provider, @RequestHeader HttpHeaders headers,
                                        HttpServletRequest request) {
        NotificationVerifier verifier = verifiers.get(provider);
        if (verifier == null) {
            return ResponseEntity.notFound().build();
        }
        MultiValueMap<String, String> queryParams;
        try {
            queryParams = queryParams(request.getQueryString());
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().build();
        }

        NotificationVerification verification = verifier.verify(new IncomingNotification(headers, queryParams));
        return switch (verification) {
            case Rejected rejected -> {
                incidents.notificationRejected(provider, rejected.reason(), rejected.providerReference(),
                        rejected.timestamp(), rejected.requestIdPresent());
                yield ResponseEntity.status(401).build();
            }
            case AcceptedWithoutReference ignored -> {
                incidents.notificationWithoutReference(provider);
                yield ResponseEntity.ok().build();
            }
            case Accepted accepted -> switch (coordinator.process(provider, accepted.providerReference())) {
                case PROCESSED, UNKNOWN_REFERENCE -> ResponseEntity.ok().build();
                case RETRY_LATER -> ResponseEntity.status(503).build();
            };
        };
    }

    // Los parámetros de la dirección, decodificados como los decodifica el servidor ("+" es un espacio), con todas
    // sus repeticiones y en orden. Una codificación inválida lanza IllegalArgumentException.
    static MultiValueMap<String, String> queryParams(String query) {
        MultiValueMap<String, String> params = new LinkedMultiValueMap<>();
        if (query == null) {
            return params;
        }
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int equals = pair.indexOf('=');
            String name = equals < 0 ? pair : pair.substring(0, equals);
            String value = equals < 0 ? "" : pair.substring(equals + 1);
            params.add(decode(name), decode(value));
        }
        return params;
    }

    private static String decode(String text) {
        return URLDecoder.decode(text, StandardCharsets.UTF_8);
    }
}
