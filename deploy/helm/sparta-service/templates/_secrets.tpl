{{/*
Secrets (NFR-SE-09): never in the chart files. Two modes, set by secrets.mode:
  local - a Kubernetes Secret built from values passed at install time
          (helm ... --set-string secretValues.SPRING_DATASOURCE_PASSWORD=...), on kind only;
  aws   - an ExternalSecret that External Secrets fills from AWS Secrets Manager.
The migration user's credentials live in a separate Secret that only the Flyway Job reads.
*/}}

{{- define "sparta-service.secretMode" -}}
{{- $mode := (.Values.secrets | default dict).mode | default "local" -}}
{{- if not (has $mode (list "local" "aws")) -}}
{{- fail (printf "secrets.mode must be local or aws, not %s" $mode) -}}
{{- end -}}
{{- $mode -}}
{{- end -}}

{{/* One Secret or ExternalSecret. Args: dict "root" . "name" <secret name> "keys" <list> "values" <map> "remoteKey" <path> "hook" <bool> */}}
{{- define "sparta-service.secretObject" -}}
{{- $root := .root -}}
{{- $mode := include "sparta-service.secretMode" $root -}}
{{- if eq $mode "local" }}
apiVersion: v1
kind: Secret
metadata:
  name: {{ .name }}
  labels:
    {{- include "sparta-service.labels" $root | nindent 4 }}
  {{- if .hook }}
  annotations:
    helm.sh/hook: pre-install,pre-upgrade
    helm.sh/hook-weight: "-5"
    helm.sh/hook-delete-policy: before-hook-creation
  {{- end }}
type: Opaque
stringData:
  {{- range .keys }}
  {{ . }}: {{ required (printf "secretValues.%s must be passed at install time (--set-string), never written in a values file" .) (index ($.values | default dict) .) | quote }}
  {{- end }}
{{- else }}
apiVersion: external-secrets.io/v1
kind: ExternalSecret
metadata:
  name: {{ .name }}
  labels:
    {{- include "sparta-service.labels" $root | nindent 4 }}
  {{- if .hook }}
  annotations:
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
{{- end }}
{{- end -}}

{{- define "sparta-service.secret" -}}
{{- if .Values.secretKeys -}}
{{- include "sparta-service.secretObject" (dict "root" . "name" (include "sparta-service.secretName" .)
      "keys" .Values.secretKeys "values" .Values.secretValues
      "remoteKey" (printf "sparta/%s" (include "sparta-service.name" .)) "hook" false) -}}
{{- end -}}
{{- end -}}

{{- define "sparta-service.migrationSecret" -}}
{{- if (.Values.database | default dict).name -}}
{{- include "sparta-service.secretObject" (dict "root" . "name" (include "sparta-service.migrationSecretName" .)
      "keys" (list "MIGRATION_DB_USERNAME" "MIGRATION_DB_PASSWORD") "values" .Values.secretValues
      "remoteKey" (printf "sparta/%s/migration" (include "sparta-service.name" .)) "hook" true) -}}
{{- end -}}
{{- end -}}
