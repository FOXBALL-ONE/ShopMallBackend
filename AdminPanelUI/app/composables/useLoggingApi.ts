import type {
  HistoryContentResponse,
  HistoryDatesResponse,
  HistoryFilesCursor,
  HistoryFilesResponse,
  LiveLogBatch,
  LoggingRuntime,
  LoggingSettings,
  LoggingSettingsUpdate,
  LoggingTemplatePreview,
} from '~/types/logging'

export const useLoggingApi = () => {
  const runtimeConfig = useRuntimeConfig()
  const adminApiBase = (runtimeConfig.public.adminApiBase as string) || 'http://127.0.0.1:8080/admin/api'
  const { get, post, put } = useHttp(adminApiBase)

  return {
    getStatus(signal?: AbortSignal) {
      return get<LoggingRuntime>('/logs/status', undefined, { signal, retry: 0, timeout: 5_000 })
    },

    getSettings() {
      return get<LoggingSettings>('/logs/settings')
    },

    previewTemplate(outputTemplate: string) {
      return post<LoggingTemplatePreview, Record<string, string>>('/logs/settings/preview', {
        output_template: outputTemplate,
      })
    },

    updateSettings(payload: LoggingSettingsUpdate) {
      const query: Record<string, unknown> = {
        root_level: payload.root_level,
        output_template: payload.output_template,
        expected_version: payload.expected_version,
        expected_settings_id: payload.expected_settings_id,
      }
      if (payload.logger_overrides.length > 0) {
        query.logger_override = payload.logger_overrides.map(item => `${item.logger_name}=${item.level}`)
      }
      return put<LoggingSettings, Record<string, unknown>>('/logs/settings', query)
    },

    getLive(params: Record<string, unknown>, signal?: AbortSignal) {
      return get<LiveLogBatch>('/logs/live', params, { signal, retry: 0 })
    },

    getDates(params?: Record<string, unknown>) {
      return get<HistoryDatesResponse>('/logs/history/dates', params)
    },

    getFiles(date: string, cursor: HistoryFilesCursor | null = null, limit = 100) {
      const params: Record<string, unknown> = { date, limit }
      if (cursor) {
        params.cursor = cursor.offset
        params.after_file = cursor.afterFile
      }
      return get<HistoryFilesResponse>('/logs/history/files', params)
    },

    getContent(params: Record<string, unknown>) {
      return get<HistoryContentResponse>('/logs/history/content', params)
    },
  }
}
