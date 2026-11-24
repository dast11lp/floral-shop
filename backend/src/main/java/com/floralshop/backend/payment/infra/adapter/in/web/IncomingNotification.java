package com.floralshop.backend.payment.infra.adapter.in.web;

import java.util.List;
import java.util.Objects;

import org.springframework.http.HttpHeaders;
import org.springframework.util.MultiValueMap;

// Lo que llegó en un aviso, tal cual, para que el verificador de su pasarela lo lea: los encabezados (sin distinguir
// mayúsculas en el nombre) y los parámetros de la dirección. Cada valor se guarda con todas sus repeticiones, porque
// un valor repetido es un caso que el verificador tiene que ver (decisión 2 del paso 4, 2026-11-24).
// Los parámetros salen solo de la dirección, nunca del cuerpo de un formulario (eso lo arma la recepción).
// El cuerpo no está: Mercado Pago no lo firma y no se lee. Si una pasarela futura firma el cuerpo, se suma aquí.
public record IncomingNotification(HttpHeaders headers, MultiValueMap<String, String> queryParams) {

    public IncomingNotification {
        Objects.requireNonNull(headers, "headers");
        Objects.requireNonNull(queryParams, "queryParams");
    }

    // Todas las veces que vino un encabezado; vacía si no vino.
    public List<String> header(String name) {
        return headers.getOrEmpty(name);
    }

    // Todas las veces que vino un parámetro de la dirección; vacía si no vino.
    public List<String> queryParam(String name) {
        List<String> values = queryParams.get(name);
        return values == null ? List.of() : values;
    }
}
