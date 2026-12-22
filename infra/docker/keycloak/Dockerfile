# 26.8.2-3 ships Red Hat OpenJDK 21.0.13.1, the vendor fix for Java4Shell (CVE-2026-114938, issue 429); 26.8.2-2
# shipped the affected 21.0.13.
FROM quay.io/keycloak/keycloak:26.8.3-0@sha256:d4b6ba7b426d96b94d4b47d631d6eaa435c86a4857785491522aec92c51bc222 AS builder

ENV KC_HEALTH_ENABLED=true
ENV KC_DB=dev-file

WORKDIR /opt/keycloak
RUN /opt/keycloak/bin/kc.sh build

FROM quay.io/keycloak/keycloak:26.8.3-0@sha256:d4b6ba7b426d96b94d4b47d631d6eaa435c86a4857785491522aec92c51bc222
COPY --from=builder --chown=keycloak:root /opt/keycloak/ /opt/keycloak/

USER 1000

WORKDIR /opt/keycloak
