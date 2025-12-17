{{/* Base name, overridable, truncated to the 63-char label limit. */}}
{{- define "codepulse.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "codepulse.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- $name := default .Chart.Name .Values.nameOverride -}}
{{- if contains $name .Release.Name -}}
{{- .Release.Name | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{- define "codepulse.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "codepulse.labels" -}}
helm.sh/chart: {{ include "codepulse.chart" . }}
{{ include "codepulse.selectorLabels" . }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
app.kubernetes.io/part-of: codepulse
{{- end -}}

{{- define "codepulse.selectorLabels" -}}
app.kubernetes.io/name: {{ include "codepulse.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{/*
Per-component labels.
Takes a dict of {root, component}; the component name becomes the
app.kubernetes.io/component label and the deployment's selector.
*/}}
{{- define "codepulse.componentLabels" -}}
{{ include "codepulse.labels" .root }}
app.kubernetes.io/component: {{ .component }}
{{- end -}}

{{- define "codepulse.componentSelectorLabels" -}}
{{ include "codepulse.selectorLabels" .root }}
app.kubernetes.io/component: {{ .component }}
{{- end -}}

{{/*
Image reference for a component.
Takes {root, image}; falls back to the shared tag, then to appVersion, so a
release only has to set one value to move every service.
*/}}
{{- define "codepulse.image" -}}
{{- $registry := .root.Values.image.registry -}}
{{- $repository := .root.Values.image.repository -}}
{{- $tag := .image.tag | default .root.Values.image.tag | default .root.Chart.AppVersion -}}
{{- printf "%s/%s/%s:%s" $registry $repository .image.name $tag -}}
{{- end -}}

{{- define "codepulse.serviceAccountName" -}}
{{- if .Values.serviceAccount.create -}}
{{- default (include "codepulse.fullname" .) .Values.serviceAccount.name -}}
{{- else -}}
{{- default "default" .Values.serviceAccount.name -}}
{{- end -}}
{{- end -}}

{{- define "codepulse.secretName" -}}
{{- default (printf "%s-secrets" (include "codepulse.fullname" .)) .Values.secrets.existingSecret -}}
{{- end -}}

{{/*
Environment shared by every service: where the database lives and how loud to
be. Secrets are referenced, never inlined, so they do not land in the
deployment spec where anyone with get-pod access can read them.
*/}}
{{- define "codepulse.commonEnv" -}}
- name: LOG_LEVEL
  value: {{ .Values.config.logLevel | quote }}
- name: DB_HOST
  value: {{ include "codepulse.postgresHost" . | quote }}
- name: DB_PORT
  value: {{ .Values.postgresql.port | quote }}
- name: DB_NAME
  value: {{ .Values.postgresql.database | quote }}
- name: DB_USER
  value: {{ .Values.postgresql.username | quote }}
- name: DB_SSLMODE
  value: {{ include "codepulse.postgresSslMode" . | quote }}
- name: DB_PASSWORD
  valueFrom:
    secretKeyRef:
      name: {{ include "codepulse.secretName" . }}
      key: database-password
{{- end -}}

{{- define "codepulse.orchestratorUrl" -}}
{{- printf "http://%s-orchestrator:%v" (include "codepulse.fullname" .) .Values.orchestrator.service.port -}}
{{- end -}}

{{- define "codepulse.mlServiceUrl" -}}
{{- printf "http://%s-ml-service:%v" (include "codepulse.fullname" .) .Values.mlService.service.port -}}
{{- end -}}

{{- define "codepulse.gatewayUrl" -}}
{{- printf "http://%s-gateway:%v" (include "codepulse.fullname" .) .Values.gateway.service.port -}}
{{- end -}}

{{/*
Data-store addresses. Each resolves to the bundled in-cluster instance when it
is enabled, and otherwise to the external address, which is then mandatory:
rendering a release that points at nothing would only fail later, at runtime.
*/}}
{{- define "codepulse.postgresHost" -}}
{{- if .Values.postgresql.enabled -}}
{{- printf "%s-postgresql" (include "codepulse.fullname" .) -}}
{{- else -}}
{{- required "postgresql.host is required when postgresql.enabled=false" .Values.postgresql.host -}}
{{- end -}}
{{- end -}}

{{/* The bundled Postgres has no TLS; external databases use the configured mode. */}}
{{- define "codepulse.postgresSslMode" -}}
{{- if .Values.postgresql.enabled -}}
disable
{{- else -}}
{{- .Values.postgresql.sslMode -}}
{{- end -}}
{{- end -}}

{{- define "codepulse.redisUrl" -}}
{{- if .Values.redis.enabled -}}
{{- printf "redis://%s-redis:6379" (include "codepulse.fullname" .) -}}
{{- else -}}
{{- required "redis.url is required when redis.enabled=false" .Values.redis.url -}}
{{- end -}}
{{- end -}}

{{- define "codepulse.prometheusUrl" -}}
{{- if .Values.prometheus.enabled -}}
{{- printf "http://%s-prometheus:9090" (include "codepulse.fullname" .) -}}
{{- else -}}
{{- .Values.prometheus.url -}}
{{- end -}}
{{- end -}}

{{/* Pod placement shared by every workload. */}}
{{- define "codepulse.scheduling" -}}
{{- with .Values.nodeSelector }}
nodeSelector:
  {{- toYaml . | nindent 2 }}
{{- end }}
{{- with .Values.tolerations }}
tolerations:
  {{- toYaml . | nindent 2 }}
{{- end }}
{{- with .Values.affinity }}
affinity:
  {{- toYaml . | nindent 2 }}
{{- end }}
{{- end -}}
