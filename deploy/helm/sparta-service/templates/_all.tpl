{{/*
Everything a service deploys. A service chart's only template is:
  {{ include "sparta-service.all" . }}
*/}}
{{- define "sparta-service.all" -}}
{{- $parts := list
      (include "sparta-service.serviceAccount" .)
      (include "sparta-service.configMap" .)
      (include "sparta-service.secret" .)
      (include "sparta-service.storeSecrets" .)
      (include "sparta-service.fileSecrets" .)
      (include "sparta-service.migrationJob" .)
      (include "sparta-service.deployment" .)
      (include "sparta-service.service" .)
      (include "sparta-service.managementService" .)
      (include "sparta-service.podDisruptionBudget" .)
      (include "sparta-service.hpa" .)
      (include "sparta-service.scaledObject" .) -}}
{{- range $parts }}
{{- if trim . }}
---
{{ trim . }}
{{- end }}
{{- end }}
{{- end -}}
