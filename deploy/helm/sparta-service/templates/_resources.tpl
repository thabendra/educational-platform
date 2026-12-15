{{/* Services, ConfigMap, ServiceAccount, PodDisruptionBudget. */}}

{{- define "sparta-service.service" -}}
{{- $ports := include "sparta-service.ports" . | fromYaml -}}
apiVersion: v1
kind: Service
metadata:
  name: {{ include "sparta-service.name" . }}
  labels:
    {{- include "sparta-service.labels" . | nindent 4 }}
spec:
  type: ClusterIP
  selector:
    {{- include "sparta-service.selectorLabels" . | nindent 4 }}
  ports:
    - name: http
      port: {{ $ports.http }}
      targetPort: http
    - name: grpc
      port: {{ $ports.grpc }}
      targetPort: grpc
      appProtocol: kubernetes.io/h2c
{{- end -}}

{{/* Management port in its own Service: never the one the gateway routes to. */}}
{{- define "sparta-service.managementService" -}}
{{- $ports := include "sparta-service.ports" . | fromYaml -}}
apiVersion: v1
kind: Service
metadata:
  name: {{ include "sparta-service.name" . }}-management
  labels:
    {{- include "sparta-service.labels" . | nindent 4 }}
    sparta.io/management: "true"
spec:
  type: ClusterIP
  selector:
    {{- include "sparta-service.selectorLabels" . | nindent 4 }}
  ports:
    - name: management
      port: {{ $ports.management }}
      targetPort: management
{{- end -}}

{{/* Settings only (never secrets): the ports and times the chart uses, plus the service's env values. */}}
{{- define "sparta-service.configMap" -}}
{{- $ports := include "sparta-service.ports" . | fromYaml -}}
{{- $shutdown := include "sparta-service.shutdown" . | fromYaml -}}
apiVersion: v1
kind: ConfigMap
metadata:
  name: {{ include "sparta-service.name" . }}
  labels:
    {{- include "sparta-service.labels" . | nindent 4 }}
data:
  SPARTA_SERVICE_HTTP_PORT: {{ $ports.http | quote }}
  SPARTA_SERVICE_GRPC_PORT: {{ $ports.grpc | quote }}
  SPARTA_SERVICE_MANAGEMENT_PORT: {{ $ports.management | quote }}
  SPARTA_SERVICE_PRESTOP_SLEEP_SEC: {{ $shutdown.prestopSleepSec | quote }}
  SPARTA_SERVICE_SHUTDOWN_GRACE_SEC: {{ $shutdown.graceSec | quote }}
  {{- with .Values.database }}
  {{- if .name }}
  SPRING_DATASOURCE_URL: {{ include "sparta-service.jdbcUrl" $ | quote }}
  {{- end }}
  {{- end }}
  {{- if (.Values.redis | default dict).enabled }}
  SPRING_DATA_REDIS_HOST: {{ include "sparta-service.redisHost" . | quote }}
  SPRING_DATA_REDIS_PORT: {{ (.Values.redis.port | default 6379) | quote }}
  {{- end }}
  {{- range $key, $value := (.Values.env | default dict) }}
  {{ $key }}: {{ $value | toString | quote }}
  {{- end }}
{{- end -}}

{{- define "sparta-service.serviceAccount" -}}
apiVersion: v1
kind: ServiceAccount
metadata:
  name: {{ include "sparta-service.name" . }}
  labels:
    {{- include "sparta-service.labels" . | nindent 4 }}
  {{- with (.Values.serviceAccount | default dict).annotations }}
  annotations:
    {{- toYaml . | nindent 4 }}
  {{- end }}
automountServiceAccountToken: {{ (.Values.serviceAccount | default dict).automountToken | default false }}
{{- end -}}

{{- define "sparta-service.podDisruptionBudget" -}}
apiVersion: policy/v1
kind: PodDisruptionBudget
metadata:
  name: {{ include "sparta-service.name" . }}
  labels:
    {{- include "sparta-service.labels" . | nindent 4 }}
spec:
  maxUnavailable: 1
  selector:
    matchLabels:
      {{- include "sparta-service.selectorLabels" . | nindent 6 }}
{{- end -}}
