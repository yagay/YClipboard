export type SettingsDetailSection =
  | 'syncAndHistorySection'
  | 'backgroundTasksSection'
  | 'permissionsSection'
  | 'gboardSection'
  | 'storageSection'
  | 'logsAndDebugSection';

export type SettingsStackParamList = {
  SettingsMain: undefined;
  SettingsDetail: { section: SettingsDetailSection };
  NetworkAutoSwitch: undefined;
  NetworkRuleEditor: { ruleId?: string; duplicateFromId?: string } | undefined;
  CurrentNetwork: undefined;
};
