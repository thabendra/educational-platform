{{/*
Secrets (NFR-SE-09): never in the chart files. Set by secrets.mode:
  local - on kind. The database and Redis Secrets <name>-db and <name>-redis already exist:
          deploy/local/scripts/up.sh creates them from deploy/local/.secrets.env (PLT-02).
          Other secrets (secretKeys) become the Secret <name>-secrets, built from values passed
          at install time (--set-string secretValues.KEY=...).
  aws   - on EKS. The chart creates ExternalSecrets with the same names and keys, which
          External Secrets fills from AWS Secrets Manager.

<name>-db holds app-username, app-password (the service) and migrator-username,
migrator-password (only the Flyway Job reads those). <name>-redis holds password.
*/}}

{{- define "sparta-service.secretMode" -}}
{{- $mode := (.Values.secrets | default dict).mode | default "local" -}}
{{- if not (has $mode (list "local" "aws")) -}}
{{- fail (printf "secrets.mode must be local or aws, not %s" $mode) -}}
{{- end -}}
{{- $mode -}}
{{- end -}}

{{- define "sparta-service.dbSecretName" -}}
{{- printf "%s-db" (include "sparta-service.name" .) -}}
{{- end -}}

{{- define "sparta-service.redisSecretName" -}}
{{- printf "%s-redis" (include "sparta-service.name" .) -}}
{{- end -}}

{{/* An ExternalSecret. Args: dict "root" . "name" <secret> "keys" <list> "remoteKey" <path> "hook" <bool> */}}
{{- define "sparta-service.externalSecret" -}}
{{- $root := .root -}}
apiVersion: external-secrets.io/v1
kind: ExternalSecret
metadata:
  name: {{ .name }}
  labels:
    {{- include "sparta-service.labels" $root | nindent 4 }}
  {{- if .hook }}
  annotations:
    # Before the Flyway Job, which needs the migrator's password.
    helm.sh/hook: pre-install,pre-upgrade
    helm.sh/hook-weight: "-5"
    helm.sh/hook-delete-policy: before-hook-creation
  {{- end }}
spec:
  refreshInterval: 1h
  secretStoreRef:
    kind: ClusterSecretStore
    name: {{ ($root.Values.secrets | default dict).store | default "aws-secrets-manager" }}
  target:
    name: {{ .name }}
  data:
    {{- range .keys }}
    - secretKey: {{ . }}
      remoteRef:
        key: {{ $.remoteKey }}
        property: {{ . }}
    {{- end }}
{{- end -}}

{{/* The service's other secrets (values.secretKeys), as environment variables of the same name. */}}
{{- define "sparta-service.secret" -}}
{{- if .Values.secretKeys -}}
{{- $name := printf "%s-secrets" (include "sparta-service.name" .) -}}
{{- if eq (include "sparta-service.secretMode" .) "local" -}}
apiVersion: v1
kind: Secret
metadata:
  name: {{ $name }}
  labels:
    {{- include "sparta-service.labels" . | nindent 4 }}
type: Opaque
stringData:
  {{- range .Values.secretKeys }}
  {{ . }}: {{ required (printf "secretValues.%s must be passed at install time (--set-string), never written in a values file" .) (index ($.Values.secretValues | default dict) .) | quote }}
  {{- end }}
{{- else -}}
{{- include "sparta-service.externalSecret" (dict "root" . "name" $name "keys" .Values.secretKeys
      "remoteKey" (printf "sparta/%s" (include "sparta-service.name" .)) "hook" false) -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{/* Database and Redis credentials: created by the chart on AWS only. */}}
{{- define "sparta-service.storeSecrets" -}}
{{- if eq (include "sparta-service.secretMode" .) "aws" -}}
{{- $name := include "sparta-service.name" . -}}
{{- if (.Values.database | default dict).name -}}
{{- include "sparta-service.externalSecret" (dict "root" . "name" (include "sparta-service.dbSecretName" .)
      "keys" (list "app-username" "app-password" "migrator-username" "migrator-password")
      "remoteKey" (printf "sparta/%s/db" $name) "hook" true) }}
{{- end }}
{{- if (.Values.redis | default dict).enabled }}
---
{{ include "sparta-service.externalSecret" (dict "root" . "name" (include "sparta-service.redisSecretName" .)
      "keys" (list "password") "remoteKey" (printf "sparta/%s/redis" $name) "hook" false) }}
{{- end -}}
{{- end -}}
{{- end -}}
