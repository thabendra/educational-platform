{{/*
Shared helpers. Defaults here are the PLT-01 Kubernetes defaults; ports and times match
contracts/config/config-catalogue.yaml (shared.service.*) and are passed to the app as
environment variables, so the chart and the app always agree.
*/}}

{{- define "sparta-service.name" -}}
{{- required "values.name is required (the service name, e.g. hello)" .Values.name -}}
{{- end -}}

{{- define "sparta-service.labels" -}}
app.kubernetes.io/name: {{ include "sparta-service.name" . }}
app.kubernetes.io/part-of: sparta
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version | quote }}
{{- end -}}

{{- define "sparta-service.selectorLabels" -}}
app.kubernetes.io/name: {{ include "sparta-service.name" . }}
{{- end -}}

{{/* The image by digest only: one image per commit, the same digest everywhere (NFR-MA-06). */}}
{{- define "sparta-service.image" -}}
{{- $image := .Values.image | default dict -}}
{{- $repository := $image.repository | default (printf "sparta/%s" (include "sparta-service.name" .)) -}}
{{- printf "%s@%s" $repository (required "image.digest is required (sha256:...); tags such as latest are not used" $image.digest) -}}
{{- end -}}

{{- define "sparta-service.ports" -}}
{{- $p := .Values.ports | default dict -}}
http: {{ $p.http | default 8080 }}
grpc: {{ $p.grpc | default 9090 }}
management: {{ $p.management | default 8081 }}
{{- end -}}

{{- define "sparta-service.shutdown" -}}
{{- $s := .Values.shutdown | default dict -}}
prestopSleepSec: {{ $s.prestopSleepSec | default 5 }}
graceSec: {{ $s.graceSec | default 20 }}
terminationGracePeriodSec: {{ $s.terminationGracePeriodSec | default 30 }}
{{- end -}}

{{/* JDBC URL of the service's own database, when it has one. */}}
{{- define "sparta-service.jdbcUrl" -}}
{{- $db := .Values.database | default dict -}}
{{- printf "jdbc:postgresql://%s:%v/%s" ($db.host | default "postgres") ($db.port | default 5432) $db.name -}}
{{- end -}}

{{/* Host of the service's own Redis: redis.host, else <redis.hostPrefix><name> (sparta-redis-<name> on kind). */}}
{{- define "sparta-service.redisHost" -}}
{{- $r := .Values.redis | default dict -}}
{{- $r.host | default (printf "%s%s" ($r.hostPrefix | default "redis-") (include "sparta-service.name" .)) -}}
{{- end -}}

{{/* OpenTelemetry: send to the collector when one is set; otherwise keep trace ids in logs only. */}}
{{- define "sparta-service.otelEnv" -}}
- name: OTEL_SERVICE_NAME
  value: {{ include "sparta-service.name" . | quote }}
{{- $otel := .Values.otel | default dict }}
{{- if $otel.endpoint }}
- name: OTEL_EXPORTER_OTLP_ENDPOINT
  value: {{ $otel.endpoint | quote }}
{{- else }}
- name: OTEL_TRACES_EXPORTER
  value: none
- name: OTEL_METRICS_EXPORTER
  value: none
- name: OTEL_LOGS_EXPORTER
  value: none
{{- end }}
{{- end -}}

{{- define "sparta-service.podSecurityContext" -}}
runAsNonRoot: true
runAsUser: 10001
runAsGroup: 10001
fsGroup: 10001
seccompProfile:
  type: RuntimeDefault
{{- end -}}

{{- define "sparta-service.containerSecurityContext" -}}
allowPrivilegeEscalation: false
readOnlyRootFilesystem: true
capabilities:
  drop: ["ALL"]
{{- end -}}
