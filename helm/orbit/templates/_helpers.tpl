{{/*
Expand the chart name.
*/}}
{{- define "orbit.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Create a default fully qualified app name.
*/}}
{{- define "orbit.fullname" -}}
{{- if .Values.fullnameOverride }}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- $name := default .Chart.Name .Values.nameOverride }}
{{- if contains $name .Release.Name }}
{{- .Release.Name | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" }}
{{- end }}
{{- end }}
{{- end }}

{{/*
Chart label (name + version).
*/}}
{{- define "orbit.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Common labels applied to every resource.
*/}}
{{- define "orbit.labels" -}}
helm.sh/chart: {{ include "orbit.chart" . }}
app.kubernetes.io/name: {{ include "orbit.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- if .Chart.AppVersion }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
{{- end }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end }}

{{/*
Selector labels — used in matchLabels / selector blocks (must be stable).
*/}}
{{- define "orbit.selectorLabels" -}}
app.kubernetes.io/name: {{ include "orbit.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{/*
Component-specific selector labels.
*/}}
{{- define "orbit.backendSelectorLabels" -}}
{{ include "orbit.selectorLabels" . }}
app.kubernetes.io/component: backend
{{- end }}

{{- define "orbit.frontendSelectorLabels" -}}
{{ include "orbit.selectorLabels" . }}
app.kubernetes.io/component: frontend
{{- end }}

{{/*
Service account name.
*/}}
{{- define "orbit.serviceAccountName" -}}
{{- if .Values.serviceAccount.create }}
{{- default (include "orbit.fullname" .) .Values.serviceAccount.name }}
{{- else }}
{{- default "default" .Values.serviceAccount.name }}
{{- end }}
{{- end }}

{{/*
Image helper — respects global.imageRegistry prefix.
Usage: {{ include "orbit.image" (dict "registry" .Values.global.imageRegistry "repo" .Values.backend.image.repository "tag" .Values.backend.image.tag) }}
*/}}
{{- define "orbit.image" -}}
{{- $registry := .registry | default "" }}
{{- $repo := .repo }}
{{- $tag := .tag | toString | default "latest" }}
{{- if $registry }}
{{- printf "%s/%s:%s" $registry $repo $tag }}
{{- else }}
{{- printf "%s:%s" $repo $tag }}
{{- end }}
{{- end }}

{{/*
Name of the shared secrets object.
*/}}
{{- define "orbit.secretName" -}}
{{- include "orbit.fullname" . }}-secrets
{{- end }}

{{/*
Name of the backend ConfigMap.
*/}}
{{- define "orbit.backendConfigName" -}}
{{- include "orbit.fullname" . }}-backend-config
{{- end }}

{{/*
Name of the frontend nginx ConfigMap.
*/}}
{{- define "orbit.frontendConfigName" -}}
{{- include "orbit.fullname" . }}-nginx-config
{{- end }}

{{/*
Name of the backend Service.
*/}}
{{- define "orbit.backendServiceName" -}}
{{- include "orbit.fullname" . }}-backend
{{- end }}

{{/*
Name of the frontend Service.
*/}}
{{- define "orbit.frontendServiceName" -}}
{{- include "orbit.fullname" . }}-frontend
{{- end }}

