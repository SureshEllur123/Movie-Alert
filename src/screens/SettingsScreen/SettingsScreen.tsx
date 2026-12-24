import React, { useState } from 'react';
import {
  Sliders,
  BatteryCharging,
  Bell,
  Volume2,
  FileText,
  Download,
  Upload,
  RotateCcw,
  Shield,
  Smartphone,
  ExternalLink,
  Code,
  Copy,
  Check,
  CheckCircle,
} from 'lucide-react';
import { db, UserSettings } from '../../services/database/storage.ts';
import { notificationService } from '../../services/notifications/notificationService.ts';
import { monitoringEngine } from '../../services/monitoring/monitoringEngine.ts';
import { isAndroidApp, nativeBridge } from '../../services/native/nativeBridge.ts';

interface SettingsScreenProps {
  onRefreshData: () => void;
}

export const SettingsScreen: React.FC<SettingsScreenProps> = ({ onRefreshData }) => {
  const [settings, setSettings] = useState<UserSettings>(() => db.getSettings());
  const [copiedExport, setCopiedExport] = useState(false);
  const [importText, setImportText] = useState('');
  const [showImportModal, setShowImportModal] = useState(false);
  const [permissionGranted, setPermissionGranted] = useState(() => notificationService.hasPermission());

  const updateSettings = (updated: Partial<UserSettings>) => {
    const next = { ...settings, ...updated };
    setSettings(next);
    db.saveSettings(next); // syncs to native Android + reschedules WorkManager
    monitoringEngine.restart(); // web interval picks up changes immediately
    onRefreshData();
  };

  const handleTestSound = () => {
    notificationService.playAlertSound();
    notificationService.triggerHaptic();
  };

  const handleRequestNotificationPermission = async () => {
    const granted = await notificationService.requestPermission();
    setPermissionGranted(granted || notificationService.hasPermission());
    if (granted) updateSettings({ systemNotificationsEnabled: true });
  };

  const handleTestNotification = async () => {
    const ok = await notificationService.sendTestNotification();
    setPermissionGranted(notificationService.hasPermission());
    if (!ok) alert('Notification permission is not granted. Tap Request Permission, or enable notifications for Cinema Alert in Android Settings.');
  };

  const handleExportData = () => {
    const json = db.exportAllData();
    navigator.clipboard.writeText(json);
    setCopiedExport(true);
    setTimeout(() => setCopiedExport(false), 2500);
  };

  const handleImportData = () => {
    if (!importText) return;
    const success = db.importAllData(importText);
    if (success) {
      setShowImportModal(false);
      setImportText('');
      onRefreshData();
    } else {
      alert('Invalid JSON format. Please verify configuration.');
    }
  };

  const handleResetData = () => {
    if (confirm('Delete all trackers, shows, notifications and logs? This cannot be undone.')) {
      db.resetAllData();
      setSettings(db.getSettings());
      onRefreshData();
    }
  };

  return (
    <div className="space-y-6 pb-24">
      {/* Title */}
      <div>
        <h2 className="text-lg font-bold text-[#F4F6FA] tracking-tight">
          Settings & Radar Configuration
        </h2>
        <p className="text-xs text-[#929BAA]">
          Manage Android background workers, notifications, and local data
        </p>
      </div>

      {/* 1. Global Monitoring */}
      <section className="p-4 rounded-2xl bg-[#151A22] border border-[#252D38] space-y-4">
        <h3 className="text-xs font-bold uppercase tracking-wider text-[#B7F36B] font-mono">
          Radar Execution
        </h3>

        <div className="flex items-center justify-between">
          <div>
            <span className="text-sm font-bold text-[#F4F6FA] block">
              Global Background Monitoring
            </span>
            <span className="text-xs text-[#929BAA]">
              Execute periodic WorkManager checks for all active trackers.
            </span>
          </div>
          <button
            onClick={() =>
              updateSettings({
                globalMonitoringEnabled: !settings.globalMonitoringEnabled,
              })
            }
            className={`w-12 h-6 rounded-full transition-colors relative p-0.5 ${
              settings.globalMonitoringEnabled ? 'bg-[#B7F36B]' : 'bg-[#252D38]'
            }`}
          >
            <div
              className={`w-5 h-5 rounded-full bg-[#090B0F] transition-transform ${
                settings.globalMonitoringEnabled ? 'translate-x-6' : 'translate-x-0'
              }`}
            />
          </button>
        </div>

        <div className="pt-3 border-t border-[#252D38]/60 space-y-2">
          <label className="text-xs font-semibold text-[#929BAA] block">
            Default Check Frequency
          </label>
          <div className="grid grid-cols-2 sm:grid-cols-4 gap-2">
            {[15, 30, 60, 0].map((mins) => (
              <button
                key={mins}
                onClick={() =>
                  updateSettings({ defaultIntervalMinutes: mins as 15 | 30 | 60 | 0 })
                }
                className={`py-2 px-3 rounded-xl border text-xs font-semibold transition-all ${
                  settings.defaultIntervalMinutes === mins
                    ? 'bg-[#B7F36B] text-[#090B0F] border-[#B7F36B]'
                    : 'bg-[#1C232E] text-[#929BAA] border-[#252D38]'
                }`}
              >
                {mins === 0 ? 'Continuous' : `${mins} Minutes`}
              </button>
            ))}
          </div>
          <p className="text-[11px] text-[#626D7D] leading-relaxed">
            Android WorkManager minimum periodic interval is 15 minutes and checks may be delayed by Doze/OEM battery savers. Continuous mode runs a foreground service (~1 min checks, persistent notification) with a 15-minute WorkManager safety net.
          </p>
        </div>
      </section>

      {/* 2. Notifications & Sounds */}
      <section className="p-4 rounded-2xl bg-[#151A22] border border-[#252D38] space-y-4">
        <h3 className="text-xs font-bold uppercase tracking-wider text-[#B7F36B] font-mono">
          Alert Feedback
        </h3>

        <div className="space-y-3">
          <div className="flex items-center justify-between">
            <div>
              <span className="text-xs font-bold text-[#F4F6FA] block">
                Two-Tone Cinema Radar Chime
              </span>
              <span className="text-[11px] text-[#929BAA]">
                Synthesized 587Hz & 880Hz audio chime via Web Audio API.
              </span>
            </div>
            <div className="flex items-center gap-2">
              <button
                onClick={handleTestSound}
                className="px-2.5 py-1 rounded-lg bg-[#1C232E] hover:bg-[#252D38] text-[11px] text-[#B7F36B] border border-[#252D38]"
              >
                Test Chime
              </button>
              <button
                onClick={() => updateSettings({ soundEnabled: !settings.soundEnabled })}
                className={`w-10 h-5 rounded-full transition-colors relative p-0.5 ${
                  settings.soundEnabled ? 'bg-[#B7F36B]' : 'bg-[#252D38]'
                }`}
              >
                <div
                  className={`w-4 h-4 rounded-full bg-[#090B0F] transition-transform ${
                    settings.soundEnabled ? 'translate-x-5' : 'translate-x-0'
                  }`}
                />
              </button>
            </div>
          </div>

          <div className="flex items-center justify-between pt-2 border-t border-[#252D38]/60">
            <div>
              <span className="text-xs font-bold text-[#F4F6FA] block">
                In-App Alert Banner
              </span>
              <span className="text-[11px] text-[#929BAA]">
                Shows a banner inside the app when a foreground check finds a change. Background alerts use real Android notifications.
              </span>
            </div>
            <button
              onClick={() =>
                updateSettings({
                  showAndroidNotificationHud: !settings.showAndroidNotificationHud,
                })
              }
              className={`w-10 h-5 rounded-full transition-colors relative p-0.5 ${
                settings.showAndroidNotificationHud ? 'bg-[#B7F36B]' : 'bg-[#252D38]'
              }`}
            >
              <div
                className={`w-4 h-4 rounded-full bg-[#090B0F] transition-transform ${
                  settings.showAndroidNotificationHud ? 'translate-x-5' : 'translate-x-0'
                }`}
              />
            </button>
          </div>

          <div className="flex items-center justify-between pt-2 border-t border-[#252D38]/60">
            <div>
              <span className="text-xs font-bold text-[#F4F6FA] block">
                System Notifications
              </span>
              <span className="text-[11px] text-[#929BAA]">
                Local Android notifications from background checks (not push/FCM), or browser notifications on web.
              </span>
            </div>
            <div className="flex items-center gap-2">
              <span className={`text-[11px] font-mono ${permissionGranted ? 'text-[#64D99B]' : 'text-[#F5BE69]'}`}>
                {permissionGranted ? 'Granted' : 'Not granted'}
              </span>
              <button
                onClick={handleRequestNotificationPermission}
                className="px-3 py-1 rounded-lg bg-[#1C232E] hover:bg-[#252D38] border border-[#252D38] text-xs font-medium text-[#F4F6FA]"
              >
                Request Permission
              </button>
              <button
                onClick={handleTestNotification}
                className="px-3 py-1 rounded-lg bg-[#B7F36B] hover:bg-[#a6e655] text-xs font-bold text-[#090B0F]"
              >
                Test Notification
              </button>
              {isAndroidApp() && (
                <button
                  onClick={() => nativeBridge()?.openNotificationSettings()}
                  className="px-3 py-1 rounded-lg bg-[#1C232E] hover:bg-[#252D38] border border-[#252D38] text-xs font-medium text-[#F4F6FA]"
                >
                  Android Settings
                </button>
              )}
            </div>
          </div>
        </div>
      </section>

      {/* 3. Android Battery Optimization Guidance */}
      <section className="p-4 rounded-2xl bg-[#151A22] border border-[#252D38] space-y-3">
        <div className="flex items-center gap-2 text-xs font-bold uppercase tracking-wider text-[#B7F36B] font-mono">
          <BatteryCharging className="w-4 h-4" />
          <span>Android Background Optimization Guide</span>
        </div>
        <p className="text-xs text-[#929BAA] leading-relaxed">
          Aggressive OEM battery managers (Samsung OneUI, Xiaomi MIUI/HyperOS, OnePlus OxygenOS) may suspend background workers during Doze mode. Alerts can still be delayed by the OS; to reduce delays:
        </p>

        <div className="space-y-2 text-xs font-mono bg-[#10141B] p-3 rounded-xl border border-[#252D38] text-[#929BAA]">
          <div className="flex items-start gap-2">
            <span className="text-[#B7F36B] font-bold">1.</span>
            <span>Open Android Settings &gt; Apps &gt; Cinema Alert.</span>
          </div>
          <div className="flex items-start gap-2">
            <span className="text-[#B7F36B] font-bold">2.</span>
            <span>Select <strong>Battery</strong> &gt; Set to <strong>Unrestricted</strong>.</span>
          </div>
          <div className="flex items-start gap-2">
            <span className="text-[#B7F36B] font-bold">3.</span>
            <span>Ensure <strong>Allow background usage</strong> is enabled.</span>
          </div>
        </div>
      </section>

      {/* 4. Data Management (Export / Import / Reset) */}
      <section className="p-4 rounded-2xl bg-[#151A22] border border-[#252D38] space-y-3">
        <h3 className="text-xs font-bold uppercase tracking-wider text-[#B7F36B] font-mono">
          Local Storage & Backup
        </h3>

        <div className="grid grid-cols-1 sm:grid-cols-3 gap-2">
          <button
            onClick={handleExportData}
            className="p-3 rounded-xl bg-[#1C232E] hover:bg-[#252D38] border border-[#252D38] text-xs font-medium text-[#F4F6FA] flex items-center justify-center gap-2 active:scale-95 transition-all"
          >
            {copiedExport ? <Check className="w-4 h-4 text-[#64D99B]" /> : <Download className="w-4 h-4 text-[#B7F36B]" />}
            <span>{copiedExport ? 'Copied to Clipboard!' : 'Export Config (JSON)'}</span>
          </button>

          <button
            onClick={() => setShowImportModal(true)}
            className="p-3 rounded-xl bg-[#1C232E] hover:bg-[#252D38] border border-[#252D38] text-xs font-medium text-[#F4F6FA] flex items-center justify-center gap-2 active:scale-95 transition-all"
          >
            <Upload className="w-4 h-4 text-[#B7F36B]" />
            <span>Import Config</span>
          </button>

          <button
            onClick={handleResetData}
            className="p-3 rounded-xl bg-[#1C232E] hover:bg-[#F07878]/20 border border-[#252D38] text-xs font-medium text-[#F07878] flex items-center justify-center gap-2 active:scale-95 transition-all"
          >
            <RotateCcw className="w-4 h-4" />
            <span>Reset All Data</span>
          </button>
        </div>
      </section>

      {/* 6. Zero-Budget & Privacy Statement */}
      <section className="p-4 rounded-2xl bg-[#151A22] border border-[#252D38] space-y-2 text-xs text-[#929BAA] leading-relaxed">
        <div className="flex items-center gap-2 text-xs font-bold text-[#F4F6FA]">
          <Shield className="w-4 h-4 text-[#64D99B]" />
          <span>On-device data • No accounts</span>
        </div>
        <p>
          Trackers, shows and history are stored on-device (WebView storage + Android Room).
          BookMyShow and District have no official public API, so checks read their public pages;
          a direct booking URL per tracker is the most reliable setup, and provider errors are
          shown in Activity instead of inventing shows.
        </p>
      </section>

      {/* Import Modal */}
      {showImportModal && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/80 backdrop-blur-sm">
          <div className="bg-[#10141B] border border-[#252D38] rounded-2xl w-full max-w-lg p-5 space-y-4">
            <h3 className="text-sm font-bold text-[#F4F6FA]">Import Cinema Radar Configuration</h3>
            <p className="text-xs text-[#929BAA]">
              Paste exported JSON below to restore your trackers and settings.
            </p>
            <textarea
              value={importText}
              onChange={(e) => setImportText(e.target.value)}
              rows={8}
              placeholder="Paste JSON here..."
              className="w-full bg-[#151A22] border border-[#252D38] focus:border-[#B7F36B] rounded-xl p-3 text-xs font-mono text-[#F4F6FA] focus:outline-none"
            />
            <div className="flex justify-end gap-2">
              <button
                onClick={() => setShowImportModal(false)}
                className="px-4 py-2 rounded-xl bg-[#151A22] border border-[#252D38] text-xs text-[#929BAA]"
              >
                Cancel
              </button>
              <button
                onClick={handleImportData}
                className="px-4 py-2 rounded-xl bg-[#B7F36B] text-[#090B0F] font-bold text-xs"
              >
                Restore Config
              </button>
            </div>
          </div>
        </div>
      )}

    </div>
  );
};
