/** A failed request is not evidence that Root or LSPosed authorization was denied. */
export function scopeRestartErrorKey(status: string) {
  switch (status) {
    case 'root_not_granted':
      return 'settings.scopeRestartRootNotGranted';
    case 'root_unavailable':
    case 'root_session_failed':
      return 'settings.scopeRestartRootSessionFailed';
    case 'target_not_running':
      return 'settings.scopeRestartTargetNotRunning';
    case 'target_ambiguous':
      return 'settings.scopeRestartTargetAmbiguous';
    case 'target_lookup_failed':
      return 'settings.scopeRestartTargetLookupFailed';
    case 'restart_rejected':
      return 'settings.scopeRestartRejected';
    case 'not_scoped':
      return 'settings.scopeRestartNotScoped';
    case 'scope_unavailable':
    case 'unavailable':
      return 'settings.scopeRestartDisconnected';
    case 'timeout':
      return 'settings.scopeRestartTimeout';
    default:
      return 'settings.scopeRestartFailed';
  }
}
