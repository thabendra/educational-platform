{{- define "sparta-service.deployment" -}}
{{- $name := include "sparta-service.name" . -}}
{{- $ports := include "sparta-service.ports" . | fromYaml -}}
{{- $shutdown := include "sparta-service.shutdown" . | fromYaml -}}
apiVersion: apps/v1
kind: Deployment
metadata:
  name: {{ $name }}
  labels:
    {{- include "sparta-service.labels" . | nindent 4 }}
spec:
  replicas: {{ .Values.replicas | default 2 }}
  revisionHistoryLimit: 5
  strategy:
    type: RollingUpdate
    rollingUpdate:
      maxUnavailable: 0
      maxSurge: 1
  selector:
    matchLabels:
      {{- include "sparta-service.selectorLabels" . | nindent 6 }}
  template:
    metadata:
      labels:
        {{- include "sparta-service.labels" . | nindent 8 }}
      annotations:
        checksum/config: {{ toJson (.Values.env | default dict) | sha256sum }}
        linkerd.io/inject: enabled
        # The mesh proxy stops after the app has finished its running requests (A-17).
        config.alpha.linkerd.io/proxy-wait-before-exit-seconds: {{ add $shutdown.prestopSleepSec $shutdown.graceSec | quote }}
    spec:
      serviceAccountName: {{ $name }}
      automountServiceAccountToken: {{ (.Values.serviceAccount | default dict).automountToken | default false }}
      terminationGracePeriodSeconds: {{ $shutdown.terminationGracePeriodSec }}
      securityContext:
        {{- include "sparta-service.podSecurityContext" . | nindent 8 }}
      # Prefer one pod per zone, then per node (A-21); still schedule when a zone has no other node.
      topologySpreadConstraints:
        - maxSkew: 1
          topologyKey: topology.kubernetes.io/zone
          whenUnsatisfiable: ScheduleAnyway
          labelSelector:
            matchLabels:
              {{- include "sparta-service.selectorLabels" . | nindent 14 }}
        - maxSkew: 1
          topologyKey: kubernetes.io/hostname
          whenUnsatisfiable: ScheduleAnyway
          labelSelector:
            matchLabels:
              {{- include "sparta-service.selectorLabels" . | nindent 14 }}
      containers:
        - name: {{ $name }}
          image: {{ include "sparta-service.image" . }}
          imagePullPolicy: IfNotPresent
          ports:
            - name: http
              containerPort: {{ $ports.http }}
            - name: grpc
              containerPort: {{ $ports.grpc }}
            - name: management
              containerPort: {{ $ports.management }}
          envFrom:
            - configMapRef:
                name: {{ $name }}
          env:
            {{- include "sparta-service.otelEnv" . | nindent 12 }}
            {{- if (.Values.database | default dict).name }}
            - name: SPRING_DATASOURCE_USERNAME
              valueFrom:
                secretKeyRef: {name: {{ include "sparta-service.dbSecretName" . }}, key: app-username}
            - name: SPRING_DATASOURCE_PASSWORD
              valueFrom:
                secretKeyRef: {name: {{ include "sparta-service.dbSecretName" . }}, key: app-password}
            {{- end }}
            {{- if (.Values.redis | default dict).enabled }}
            - name: SPRING_DATA_REDIS_PASSWORD
              valueFrom:
                secretKeyRef: {name: {{ include "sparta-service.redisSecretName" . }}, key: password}
            {{- end }}
            {{- range (.Values.secretKeys | default list) }}
            - name: {{ . }}
              valueFrom:
                secretKeyRef:
                  name: {{ printf "%s-secrets" (include "sparta-service.name" $) }}
                  key: {{ . }}
            {{- end }}
          resources:
            {{- toYaml (.Values.resources | default (dict "requests" (dict "cpu" "250m" "memory" "512Mi") "limits" (dict "cpu" "1" "memory" "768Mi"))) | nindent 12 }}
          startupProbe:
            httpGet: {path: /actuator/health/liveness, port: management}
            periodSeconds: 5
            failureThreshold: 24
          livenessProbe:
            httpGet: {path: /actuator/health/liveness, port: management}
            periodSeconds: 10
            failureThreshold: 3
          readinessProbe:
            httpGet: {path: /actuator/health/readiness, port: management}
            periodSeconds: 5
            failureThreshold: 2
          lifecycle:
            preStop:
              # Leave the load balancing before Spring starts its graceful shutdown.
              sleep:
                seconds: {{ $shutdown.prestopSleepSec }}
          securityContext:
            {{- include "sparta-service.containerSecurityContext" . | nindent 12 }}
          volumeMounts:
            - name: tmp
              mountPath: /tmp
      volumes:
        - name: tmp
          emptyDir: {}
{{- end -}}
