{{/*
Optional Ingress (ingress.enabled). Normally only the gateway's chart has one (GW-01); until the
gateway exists, the hello chart's local values add an Ingress for /hello (PLT-02).
*/}}
{{- define "sparta-service.ingress" -}}
{{- $ing := .Values.ingress | default dict -}}
{{- if $ing.enabled -}}
{{- $name := include "sparta-service.name" . -}}
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: {{ $name }}
  labels:
    {{- include "sparta-service.labels" . | nindent 4 }}
spec:
  ingressClassName: {{ $ing.className | default "nginx" }}
  rules:
    - http:
        paths:
          {{- range (required "ingress.paths is required when ingress.enabled is true" $ing.paths) }}
          - path: {{ . }}
            pathType: Prefix
            backend:
              service:
                name: {{ $name }}
                port:
                  name: http
          {{- end }}
{{- end -}}
{{- end -}}
