{{/*
Flyway migration Job (§8.14): runs before the new pods start (pre-install / pre-upgrade hook),
with the migration user, using the service's own image in migrate-only mode
(SPARTA_MIGRATE_ONLY=true: Flyway runs, then the process exits). The app user never changes the schema.
*/}}
{{- define "sparta-service.migrationJob" -}}
{{- if (.Values.database | default dict).name -}}
{{- $name := include "sparta-service.name" . -}}
apiVersion: batch/v1
kind: Job
metadata:
  name: {{ $name }}-migrate
  labels:
    {{- include "sparta-service.labels" . | nindent 4 }}
  annotations:
    helm.sh/hook: pre-install,pre-upgrade
    helm.sh/hook-weight: "0"
    helm.sh/hook-delete-policy: before-hook-creation,hook-succeeded
spec:
  backoffLimit: 6
  activeDeadlineSeconds: 600
  template:
    metadata:
      labels:
        app.kubernetes.io/name: {{ $name }}-migrate
      annotations:
        linkerd.io/inject: disabled
    spec:
      restartPolicy: OnFailure
      automountServiceAccountToken: false
      securityContext:
        {{- include "sparta-service.podSecurityContext" . | nindent 8 }}
      containers:
        - name: migrate
          image: {{ include "sparta-service.image" . }}
          imagePullPolicy: IfNotPresent
          env:
            - name: SPARTA_MIGRATE_ONLY
              value: "true"
            - name: SPRING_DATASOURCE_URL
              value: {{ include "sparta-service.jdbcUrl" . | quote }}
            - name: SPRING_DATASOURCE_USERNAME
              valueFrom:
                secretKeyRef: {name: {{ include "sparta-service.migrationSecretName" . }}, key: MIGRATION_DB_USERNAME}
            - name: SPRING_DATASOURCE_PASSWORD
              valueFrom:
                secretKeyRef: {name: {{ include "sparta-service.migrationSecretName" . }}, key: MIGRATION_DB_PASSWORD}
            {{- include "sparta-service.otelEnv" . | nindent 12 }}
          resources:
            requests: {cpu: 100m, memory: 384Mi}
            limits: {cpu: "1", memory: 768Mi}
          securityContext:
            {{- include "sparta-service.containerSecurityContext" . | nindent 12 }}
          volumeMounts:
            - name: tmp
              mountPath: /tmp
      volumes:
        - name: tmp
          emptyDir: {}
{{- end -}}
{{- end -}}
