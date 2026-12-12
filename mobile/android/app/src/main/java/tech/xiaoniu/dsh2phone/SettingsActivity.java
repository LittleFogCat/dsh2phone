package tech.xiaoniu.dsh2phone;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;

public final class SettingsActivity extends AppCompatActivity {
    private PairStore store;
    private Pairing pairing;
    private MaterialSwitch allowBadCertSwitch;
    private MaterialSwitch lanDirectSwitch;
    private MaterialSwitch shrinkUploadsSwitch;
    private MaterialSwitch pullRefreshSwitch;
    private TextView host;
    private TextView device;
    private TextView cacheSize;
    private TextView logStatus;
    private boolean updatingSwitch;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        Bars.apply(this, findViewById(R.id.root));
        AppLog.init(this);
        store = new PairStore(this);
        pairing = store.load();

        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        toolbar.setNavigationOnClickListener(v -> finish());

        host = findViewById(R.id.settingsHost);
        device = findViewById(R.id.settingsDevice);
        cacheSize = findViewById(R.id.settingsCacheSize);
        allowBadCertSwitch = findViewById(R.id.allowBadCertSwitch);
        lanDirectSwitch = findViewById(R.id.lanDirectSwitch);
        shrinkUploadsSwitch = findViewById(R.id.shrinkUploadsSwitch);
        pullRefreshSwitch = findViewById(R.id.pullRefreshSwitch);
        TextView version = findViewById(R.id.settingsVersion);
        TextView build = findViewById(R.id.settingsBuild);
        TextView ua = findViewById(R.id.settingsUa);
        TextView origin = findViewById(R.id.settingsOrigin);

        version.setText(getString(R.string.settings_version_label) + " " + versionName());
        build.setText(getString(R.string.settings_build_label) + " "
                + (isDebugBuild() ? getString(R.string.settings_build_debug) : getString(R.string.settings_build_release)));
        ua.setText(AppIdentity.userAgent(this));

        if (pairing == null) {
            host.setText(R.string.settings_no_pairing);
            device.setText("");
            origin.setText("—");
            allowBadCertSwitch.setEnabled(false);
            View repair = findViewById(R.id.settingsRepair);
            View unpair = findViewById(R.id.settingsUnpair);
            repair.setEnabled(false);
            repair.setAlpha(0.45f);
            unpair.setEnabled(false);
            unpair.setAlpha(0.45f);
        } else {
            host.setText(pairing.origin);
            device.setText(getString(R.string.paired_device_format, pairing.deviceName) + "\n"
                    + getString(R.string.paired_at_format,
                    android.text.format.DateFormat.format("yyyy-MM-dd HH:mm", pairing.pairedAt)));
            origin.setText(pairing.origin);
            updatingSwitch = true;
            allowBadCertSwitch.setChecked(pairing.allowBadCert);
            updatingSwitch = false;
            allowBadCertSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (updatingSwitch) return;
                if (isChecked) confirmAllowBadCert();
                else store.setAllowBadCert(false);
            });
        }

        lanDirectSwitch.setChecked(AppPrefs.lanDirectEnabled(this));
        lanDirectSwitch.setEnabled(pairing != null);
        lanDirectSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            AppPrefs.setLanDirectEnabled(this, isChecked);
            if (pairing != null) {
                Toast.makeText(this, R.string.settings_lan_direct_changed, Toast.LENGTH_SHORT).show();
            }
        });

        shrinkUploadsSwitch.setChecked(AppPrefs.shrinkUploads(this));
        shrinkUploadsSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            AppPrefs.setShrinkUploads(this, isChecked);
            Toast.makeText(this, R.string.settings_shrink_uploads_changed, Toast.LENGTH_SHORT).show();
        });

        pullRefreshSwitch.setChecked(AppPrefs.pullRefreshEnabled(this));
        pullRefreshSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            AppPrefs.setPullRefreshEnabled(this, isChecked);
            Toast.makeText(this, R.string.settings_pull_refresh_changed, Toast.LENGTH_SHORT).show();
        });

        findViewById(R.id.settingsRepair).setOnClickListener(v -> {
            Intent intent = new Intent(this, MainActivity.class);
            intent.putExtra(MainActivity.EXTRA_SCAN_NOW, true);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
            finish();
        });
        findViewById(R.id.settingsUnpair).setOnClickListener(v -> confirmUnpair());
        findViewById(R.id.copyDiagnostics).setOnClickListener(v -> copyDiagnostics());
        findViewById(R.id.checkUpdates).setOnClickListener(v ->
                UpdateManager.check(this, store.load(), true));
        findViewById(R.id.clearCache).setOnClickListener(v -> {
            new StaticCache(this).clear();
            updateCacheSize();
            Toast.makeText(this, R.string.settings_cache_cleared, Toast.LENGTH_SHORT).show();
        });
        logStatus = findViewById(R.id.settingsLogStatus);
        updateLogStatus();
        findViewById(R.id.uploadLogs).setOnClickListener(v -> uploadLogs());
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateCacheSize();
        updateLogStatus();
    }

    /** 本机日志大小：用户点「上传」前应该知道有没有东西可传、占了多少空间。 */
    private void updateLogStatus() {
        if (logStatus == null) return;
        logStatus.setText(getString(R.string.settings_log_size_format,
                formatBytes(AppLog.totalBytes(this))));
    }

    /**
     * 手动上传日志到电脑。
     *
     * 走公网中继而不是局域网直连：设置页没有 WebView 的证书锁定上下文，而公网链路的证书
     * 是正常签发的，不需要额外处理。真连不上时日志也不会丢——它一直留在本机，下次再传。
     */
    private void uploadLogs() {
        final Pairing current = pairing;
        if (current == null) {
            logStatus.setText(R.string.settings_upload_no_pairing);
            return;
        }
        if (AppLog.totalBytes(this) <= 0L) {
            logStatus.setText(R.string.settings_upload_nothing);
            return;
        }
        logStatus.setText(R.string.settings_uploading);
        AppLog.i("upload", "用户手动上传日志");
        new Thread(() -> {
            AppLogUploader.Result result = AppLogUploader.upload(
                    getApplicationContext(), current, current.origin, false, null);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (result.ok) {
                    String text = getString(R.string.settings_upload_ok,
                            result.chunks, formatBytes(result.bytes));
                    logStatus.setText(text);
                    Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
                } else {
                    logStatus.setText(getString(R.string.settings_upload_failed, result.error));
                }
            });
        }, "dsh2phone-logup").start();
    }

    private void updateCacheSize() {
        if (cacheSize == null) return;
        StaticCache cache = new StaticCache(this);
        cacheSize.setText(getString(R.string.settings_cache_size,
                formatBytes(cache.sizeBytes()), cache.count()));
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024 * 1024) {
            return String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0);
        }
        return String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0);
    }

    private void confirmAllowBadCert() {
        if (pairing == null) {
            setSwitch(false);
            return;
        }
        String hostLabel = pairing.origin;
        try {
            Uri parsed = Uri.parse(pairing.origin);
            if (parsed.getAuthority() != null) hostLabel = parsed.getAuthority();
        } catch (Exception ignored) {
            // 保持 origin 原文。
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.settings_allow_bad_cert_warning_title)
                .setMessage(getString(R.string.settings_allow_bad_cert_warning_body, hostLabel))
                .setCancelable(false)
                .setNegativeButton(R.string.action_cancel, (d, w) -> setSwitch(false))
                .setPositiveButton(R.string.settings_allow_bad_cert_confirm, (d, w) -> {
                    if (!store.setAllowBadCert(true)) {
                        Toast.makeText(this, R.string.generic_error, Toast.LENGTH_SHORT).show();
                        setSwitch(false);
                    } else {
                        pairing = pairing.withAllowBadCert(true);
                    }
                })
                .show();
    }

    private void setSwitch(boolean checked) {
        updatingSwitch = true;
        allowBadCertSwitch.setChecked(checked);
        updatingSwitch = false;
    }

    private void confirmUnpair() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.settings_unpair_title)
                .setMessage(R.string.settings_unpair_body)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.settings_unpair_confirm, (d, w) -> {
                    store.clear();
                    new StaticCache(SettingsActivity.this).clear();
                    android.webkit.CookieManager.getInstance().removeAllCookies(null);
                    android.webkit.CookieManager.getInstance().flush();
                    setResult(RESULT_OK);
                    finish();
                })
                .show();
    }

    private void copyDiagnostics() {
        StaticCache cache = new StaticCache(this);
        String text = "app=" + getPackageName()
                + "\nversion=" + versionName()
                + "\nbuild=" + (isDebugBuild() ? "debug" : "release")
                + "\nua=" + AppIdentity.userAgent(this)
                + "\norigin=" + (pairing == null ? "—" : pairing.origin)
                + "\ndevice=" + (pairing == null ? "—" : pairing.deviceName)
                + "\ncache=" + formatBytes(cache.sizeBytes()) + "/" + cache.count();
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("dsh2phone diagnostics", text));
            Toast.makeText(this, R.string.settings_copied, Toast.LENGTH_SHORT).show();
        }
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "1.0.0";
        }
    }

    private boolean isDebugBuild() {
        return (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }
}
