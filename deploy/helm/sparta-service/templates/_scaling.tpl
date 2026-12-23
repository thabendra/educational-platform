{{/*
Scaling (PLT-11, §9.2). Set by values.scaling:
  hpa:  {enabled: true, min: 2, max: 4, cpu: 70}    the default on AWS: a HorizontalPodAutoscaler on CPU
                                                     (deploy/helm/values/local.yaml turns it off on kind)
  keda: {enabled: false, min: 2, max: 6, triggers: [{type, metadata}], authentication: aws}
        a KEDA ScaledObject instead (open sockets, queue length); KEDA makes its own HPA, so hpa is ignored.
        Every trigger authenticates with the ClusterTriggerAuthentication named in authentication (KEDA's own
        Pod Identity, deploy/platform). min 0 lets the worker stop when its queue is empty.
With either, the Deployment leaves out replicas: the autoscaler owns the count, and an upgrade doesn't reset it.
*/}}

{{- define "sparta-service.kedaOn" -}}
{{- dig "scaling" "keda" "enabled" false .Values.AsMap -}}
{{- end -}}

{{- define "sparta-service.hpaOn" -}}
{{- and (dig "scaling" "hpa" "enabled" true .Values.AsMap) (eq (include "sparta-service.kedaOn" .) "false") -}}
{{- end -}}

{{- define "sparta-service.autoscaled" -}}
{{- or (eq (include "sparta-service.kedaOn" .) "true") (eq (include "sparta-service.hpaOn" .) "true") -}}
{{- end -}}

{{- define "sparta-service.hpa" -}}
{{- if eq (include "sparta-service.hpaOn" .) "true" -}}
{{- $h := dig "scaling" "hpa" dict .Values.AsMap -}}
{{- $min := dig "min" 2 $h | int -}}
{{- $max := dig "max" 4 $h | int -}}
{{- if or (lt $min 1) (lt $max $min) -}}
{{- fail (printf "scaling.hpa needs 1 <= min <= max (min %d, max %d)" $min $max) -}}
{{- end -}}
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  name: {{ include "sparta-service.name" . }}
  labels:
    {{- include "sparta-service.labels" . | nindent 4 }}
spec:
  scaleTargetRef:
    apiVersion: apps/v1
    kind: Deployment
    name: {{ include "sparta-service.name" . }}
  minReplicas: {{ $min }}
  maxReplicas: {{ $max }}
  metrics:
    - type: Resource
      resource:
        name: cpu
        target:
          type: Utilization
          averageUtilization: {{ dig "cpu" 70 $h | int }}
{{- end -}}
{{- end -}}

{{- define "sparta-service.scaledObject" -}}
{{- if eq (include "sparta-service.kedaOn" .) "true" -}}
{{- $k := dig "scaling" "keda" dict .Values.AsMap -}}
{{- $min := dig "min" 2 $k | int -}}
{{- $max := dig "max" 6 $k | int -}}
{{- if or (lt $min 0) (lt $max 1) (lt $max $min) -}}
{{- fail (printf "scaling.keda needs 0 <= min <= max and max >= 1 (min %d, max %d)" $min $max) -}}
{{- end -}}
{{- $triggers := dig "triggers" list $k -}}
{{- if not $triggers -}}
{{- fail "scaling.keda.enabled needs at least one trigger (scaling.keda.triggers)" -}}
{{- end -}}
{{- $auth := dig "authentication" "aws" $k -}}
apiVersion: keda.sh/v1alpha1
kind: ScaledObject
metadata:
  name: {{ include "sparta-service.name" . }}
  labels:
    {{- include "sparta-service.labels" . | nindent 4 }}
spec:
  scaleTargetRef:
    name: {{ include "sparta-service.name" . }}
  minReplicaCount: {{ $min }}
  maxReplicaCount: {{ $max }}
  pollingInterval: {{ dig "pollingInterval" 30 $k | int }}
  cooldownPeriod: {{ dig "cooldownPeriod" 300 $k | int }}
  triggers:
    {{- range $triggers }}
    - type: {{ required "every scaling.keda trigger needs a type" .type }}
      metadata:
        {{- toYaml (required "every scaling.keda trigger needs metadata" .metadata) | nindent 8 }}
      authenticationRef:
        name: {{ $auth }}
        kind: ClusterTriggerAuthentication
    {{- end }}
{{- end -}}
{{- end -}}
