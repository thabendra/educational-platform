{{/*
OpenTelemetry agent settings that change per environment (PLT-08 main flow step 2). The rules that are
the same everywhere (no headers, SQL sanitising, log context, Micrometer bridge) are in the image:
deploy/docker/otel-agent.properties. These variables take precedence over that file.

Values:
  otel.endpoint          OTLP gRPC address of the collector; empty = send nothing (stdout logs only)
  otel.environment       local | aws  (resource attribute deployment.environment)
  otel.sampleRatio       shared.observability.trace-sample-ratio (catalogue default 1.0)
  otel.metricExportIntervalSec  shared.observability.metric-export-interval-sec (catalogue default 30)
  version                the commit id of the image (resource attribute service.version)
*/}}
{{- define "sparta-service.otelEnv" -}}
{{- $otel := .Values.otel | default dict -}}
- name: OTEL_SERVICE_NAME
  value: {{ include "sparta-service.name" . | quote }}
- name: OTEL_POD_NAME
  valueFrom:
    fieldRef: {fieldPath: metadata.name}
- name: OTEL_POD_NAMESPACE
  valueFrom:
    fieldRef: {fieldPath: metadata.namespace}
- name: OTEL_RESOURCE_ATTRIBUTES
  value: {{ printf "service.version=%s,deployment.environment=%s,k8s.pod.name=$(OTEL_POD_NAME),k8s.namespace.name=$(OTEL_POD_NAMESPACE)" (.Values.version | default "unknown" | toString) ($otel.environment | default "local") | quote }}
- name: OTEL_PROPAGATORS
  value: tracecontext,baggage
- name: OTEL_TRACES_SAMPLER
  value: parentbased_traceidratio
- name: OTEL_TRACES_SAMPLER_ARG
  value: {{ $otel.sampleRatio | default "1.0" | toString | quote }}
- name: OTEL_METRIC_EXPORT_INTERVAL
  value: {{ mul ($otel.metricExportIntervalSec | default 30) 1000 | toString | quote }}
{{- if $otel.endpoint }}
- name: OTEL_EXPORTER_OTLP_ENDPOINT
  value: {{ $otel.endpoint | quote }}
- name: OTEL_EXPORTER_OTLP_PROTOCOL
  value: grpc
- name: OTEL_LOGS_EXPORTER
  value: otlp
{{- else }}
- name: OTEL_TRACES_EXPORTER
  value: none
- name: OTEL_METRICS_EXPORTER
  value: none
- name: OTEL_LOGS_EXPORTER
  value: none
{{- end }}
{{- end -}}
