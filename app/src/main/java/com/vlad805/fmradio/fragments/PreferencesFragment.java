package com.vlad805.fmradio.fragments;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.preference.EditTextPreference;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.SwitchPreferenceCompat;
import androidx.preference.TwoStatePreference;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.transition.MaterialSharedAxis;
import com.vlad805.fmradio.BuildConfig;
import com.vlad805.fmradio.R;
import com.vlad805.fmradio.RFMApplication;
import com.vlad805.fmradio.Storage;
import com.vlad805.fmradio.Utils;
import com.vlad805.fmradio.activity.AboutActivity;
import com.vlad805.fmradio.enums.AppTheme;
import com.vlad805.fmradio.enums.TunerDriver;
import com.vlad805.fmradio.helper.ProgressDialog;
import com.vlad805.fmradio.helper.TunerDriverDetector;
import com.vlad805.fmradio.preferences.BandUtils;
import com.vlad805.fmradio.service.fm.implementation.NativeTunerController;

import org.json.JSONObject;

import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.vlad805.fmradio.Utils.fetch;

/**
 * vlad805 (c) 2020
 */
public class PreferencesFragment extends PreferenceFragmentCompat implements Preference.OnPreferenceClickListener {
	/** Permission request used when enabling continuous FM capture. */
	private static final int REQUEST_RECORD_AUDIO_FOR_PRE_ROLL = 1001;
	private static final String KEY_ABOUT = "pref_about";
	private static final String KEY_INFO_VERSION = "pref_info_version";
	private static final String TAG = "RFM-Prefs";
	private static final AtomicBoolean NATIVE_BACKEND_PROBE_STARTED = new AtomicBoolean(false);

	private ProgressDialog mProgress;


	@Override
	public void onCreatePreferences(final Bundle savedInstanceState, final String rootKey) {
		setExitTransition(new MaterialSharedAxis(MaterialSharedAxis.X, true));
		setReenterTransition(new MaterialSharedAxis(MaterialSharedAxis.X, false));
		if (rootKey != null) {
			setEnterTransition(new MaterialSharedAxis(MaterialSharedAxis.X, true));
			setReturnTransition(new MaterialSharedAxis(MaterialSharedAxis.X, false));
		}

		final Context context = requireContext();
		final Storage storage = Storage.get(context);
		final TunerDriver driver = TunerDriverDetector.getTunerDriver(context);
		final boolean nativeProbeRequired = TunerDriverDetector.requiresNativeBackendProbe(context);

		if (!nativeProbeRequired && driver.hasKnownCapabilities() && storage.getRegion() == BandUtils.BAND_OIRT && !driver.supportsOirtBand()) {
			storage.setRegion(BandUtils.BAND_EUROPE);
		} else if (
				!nativeProbeRequired &&
				driver.hasKnownCapabilities() &&
				!driver.supportsJapanWide() &&
				storage.getRegion() == BandUtils.BAND_JAPAN_WIDE
		) {
			storage.setRegion(BandUtils.BAND_JAPAN_STANDARD);
		}

		setPreferencesFromResource(R.xml.preferences, rootKey);

		configureBackendCapabilities(driver, !nativeProbeRequired);
		configureInteractivePreferences(driver);
		maybeRefreshBackendFromNative();
	}

	@Override
	public void onStart() {
		super.onStart();
		if (getActivity() instanceof AppCompatActivity) {
			final ActionBar ab = ((AppCompatActivity) getActivity()).getSupportActionBar();
			if (ab != null) {
				final CharSequence title = getPreferenceScreen() != null ? getPreferenceScreen().getTitle() : null;
				ab.setTitle(title != null && title.length() > 0 ? title : getString(R.string.pref_activity_title));
			}
		}
	}

	@Override
	public void onViewCreated(@NonNull final View view, @Nullable final Bundle savedInstanceState) {
		super.onViewCreated(view, savedInstanceState);

		setDivider(null);
		setDividerHeight(0);

		final RecyclerView listView = getListView();
		listView.setTransitionGroup(true);
		final float density = getResources().getDisplayMetrics().density;
		final int bottomPad = Math.round(16f * density);
		listView.setPadding(listView.getPaddingLeft(), listView.getPaddingTop(), listView.getPaddingRight(), bottomPad);
		listView.setClipToPadding(false);
	}

	@Override
	public void onDisplayPreferenceDialog(@NonNull final Preference preference) {
		if (preference instanceof ListPreference) {
			final ListPreference listPref = (ListPreference) preference;
			final CharSequence[] entries = listPref.getEntries();
			final CharSequence[] entryValues = listPref.getEntryValues();
			final int checkedIndex = listPref.findIndexOfValue(listPref.getValue());

			new MaterialAlertDialogBuilder(requireContext())
					.setTitle(listPref.getDialogTitle() != null ? listPref.getDialogTitle() : listPref.getTitle())
					.setSingleChoiceItems(entries, checkedIndex, (dialog, which) -> {
						if (which >= 0 && entryValues != null && which < entryValues.length) {
							final String value = entryValues[which].toString();
							if (listPref.callChangeListener(value)) {
								listPref.setValue(value);
							}
						}
						dialog.dismiss();
					})
					.setNegativeButton(android.R.string.cancel, null)
					.show();
			return;
		}

		if (preference instanceof EditTextPreference) {
			final EditTextPreference editPref = (EditTextPreference) preference;
			final View content = LayoutInflater.from(requireContext()).inflate(R.layout.pref_dialog_edittext, null);
			final TextView messageView = content.findViewById(R.id.pref_dialog_message);
			final TextInputEditText editText = content.findViewById(R.id.pref_dialog_edit);

			if (editPref.getDialogMessage() != null) {
				messageView.setText(editPref.getDialogMessage());
				messageView.setVisibility(View.VISIBLE);
			}

			final int inputType = Storage.Key.TUNER_ANTENNA.equals(editPref.getKey())
					? InputType.TYPE_CLASS_NUMBER
					: InputType.TYPE_CLASS_TEXT;
			editText.setInputType(inputType);
			if (editPref.getText() != null) {
				editText.setText(editPref.getText());
				editText.setSelection(editPref.getText().length());
			}

			new MaterialAlertDialogBuilder(requireContext())
					.setTitle(editPref.getDialogTitle() != null ? editPref.getDialogTitle() : editPref.getTitle())
					.setView(content)
					.setNegativeButton(android.R.string.cancel, null)
					.setPositiveButton(android.R.string.ok, (dialog, which) -> {
						final String value = editText.getText() != null ? editText.getText().toString() : "";
						if (editPref.callChangeListener(value)) {
							editPref.setText(value);
						}
					})
					.show();
			return;
		}

		super.onDisplayPreferenceDialog(preference);
	}


	/**
	 * Old installations may have cached the legacy QCOM fallback before the
	 * native detector learned to identify RTC6226 from the bound-driver link.
	 * When the app cannot read either sysfs identity, ask the root native probe
	 * once per process and update this live preference screen with its answer.
	 */
	private void maybeRefreshBackendFromNative() {
		if (
				!TunerDriverDetector.requiresNativeBackendProbe(requireContext()) ||
				!NATIVE_BACKEND_PROBE_STARTED.compareAndSet(false, true)
		) {
			return;
		}

		final ListPreference region = findPreference(Storage.Key.TUNER_REGION);
		if (region != null) {
			region.setEnabled(false);
		}

		final Context appContext = requireContext().getApplicationContext();
		new Thread(() -> {
			final NativeTunerController.ProbeResult result =
					NativeTunerController.probeDevice(appContext);
			new Handler(Looper.getMainLooper()).post(() -> {
				if (!isAdded()) {
					NATIVE_BACKEND_PROBE_STARTED.set(false);
					return;
				}

				final ListPreference currentRegion = findPreference(Storage.Key.TUNER_REGION);
				if (currentRegion != null) {
					currentRegion.setEnabled(true);
					currentRegion.setSummaryProvider(ListPreference.SimpleSummaryProvider.getInstance());
				}

				if (result.getStatus() == NativeTunerController.ProbeResult.Status.OK) {
					// The probe persists the token before returning. Rebuild the
					// capabilities and preference entries without recreating the screen.
					configureBackendCapabilities(result.getDriver());
					configureInteractivePreferences(result.getDriver());
				} else {
					// Let the next visit retry, and leave a useful breadcrumb for
					// device-specific diagnostics if the root probe itself fails.
					NATIVE_BACKEND_PROBE_STARTED.set(false);
					Log.w(TAG, "Native backend reprobe failed: " + result.getStatus()
							+ (result.getErrorMessage() != null ? " (" + result.getErrorMessage() + ")" : ""));
				}
			});
		}, "RFM-BackendProbe").start();
	}

	private void configureBackendCapabilities(final TunerDriver driver) {
		configureBackendCapabilities(driver, true);
	}

	private void configureBackendCapabilities(
			final TunerDriver driver,
			final boolean normalizeStoredBand
	) {
		if (!driver.hasKnownCapabilities()) {
			return;
		}

		final ListPreference region = findPreference(Storage.Key.TUNER_REGION);
		if (region != null && driver == TunerDriver.V4L2_RTC6226) {
			region.setEntries(R.array.pref_tuner_region_entries_rtc6226);
			region.setEntryValues(R.array.pref_tuner_region_values_rtc6226);
			if (normalizeStoredBand && !driver.supportsBand(Storage.get(requireContext()).getRegion())) {
				region.setValue(String.valueOf(BandUtils.BAND_EUROPE));
			}
		} else if (
				normalizeStoredBand &&
				region != null &&
				!driver.supportsOirtBand() &&
				Storage.get(requireContext()).getRegion() == BandUtils.BAND_OIRT
		) {
			region.setValue(String.valueOf(BandUtils.BAND_EUROPE));
		}

		if (normalizeStoredBand && driver != TunerDriver.V4L2_RTC6226 && !driver.supportsJapanWide() && region != null) {
			region.setEntries(R.array.pref_tuner_region_entries_narrow_japan);
			region.setEntryValues(R.array.pref_tuner_region_values_narrow_japan);
			if (String.valueOf(BandUtils.BAND_JAPAN_WIDE).equals(region.getValue())) {
				region.setValue(String.valueOf(BandUtils.BAND_JAPAN_STANDARD));
			}
		}

		if (!driver.supportsSoftMute()) {
			disableUnsupportedPreference(findPreference(Storage.Key.TUNER_SOFT_MUTE));
		}

		if (!driver.supportsNotchFilter()) {
			disableUnsupportedPreference(findPreference(Storage.Key.TUNER_NOTCH_FILTER));
		}

		if (!driver.supportsAntenna()) {
			disableUnsupportedPreference(findPreference(Storage.Key.TUNER_ANTENNA));
		}

		if (!driver.supportsAutoAf()) {
			disableUnsupportedPreference(findPreference(Storage.Key.RDS_AUTO_AF));
		}
	}

	private void configureInteractivePreferences(final TunerDriver driver) {
		if (!driver.hasKnownCapabilities() || driver.supportsAntenna()) {
			final EditTextPreference antenna = findPreference(Storage.Key.TUNER_ANTENNA);
			if (antenna != null) {
				antenna.setOnBindEditTextListener(editText -> editText.setInputType(InputType.TYPE_CLASS_NUMBER));
				antenna.setOnPreferenceChangeListener((preference, newValue) -> {
					final String raw = newValue instanceof String ? (String) newValue : null;
					if (!Storage.isValidNonNegativeInt(raw)) {
						Toast.makeText(requireContext(), R.string.pref_tuner_antenna_error, Toast.LENGTH_SHORT).show();
						return false;
					}
					return true;
				});
			}
		}

		for (final String key : new String[]{Storage.Key.RECORDING_DIRECTORY, Storage.Key.RECORDING_FILENAME}) {
			final EditTextPreference textPref = findPreference(key);
			if (textPref != null) {
				textPref.setOnBindEditTextListener(editText -> editText.setInputType(InputType.TYPE_CLASS_TEXT));
			}
		}

		final SwitchPreferenceCompat savePast = findPreference(Storage.Key.RECORDING_SAVE_PAST);
		if (savePast != null) {
			savePast.setOnPreferenceChangeListener((preference, newValue) -> {
				if (!(boolean) newValue) {
					return true;
				}

				new MaterialAlertDialogBuilder(requireContext())
						.setTitle(R.string.pref_recording_save_past_warning_title)
						.setMessage(R.string.pref_recording_save_past_warning_message)
						.setNegativeButton(android.R.string.cancel, null)
						.setPositiveButton(android.R.string.ok, (dialog, which) -> enablePreRoll(savePast))
						.show();
				return false;
			});
		}

		final Preference theme = findPreference(Storage.Key.APP_THEME);
		if (theme != null) {
			theme.setOnPreferenceChangeListener((preference, newValue) -> {
				final String raw = newValue instanceof String ? (String) newValue : null;
				RFMApplication.applyTheme(AppTheme.fromPreferenceValue(raw));
				return true;
			});
		}

        if (driver == TunerDriver.V4L2_RTC6226) {
            final ListPreference region = findPreference(Storage.Key.TUNER_REGION);
            if (region != null) {
                region.setOnPreferenceChangeListener((preference, newValue) -> {
                    final boolean oirt = Integer.parseInt(newValue.toString()) == BandUtils.BAND_OIRT;
                    updateOirtPreferences(driver, oirt);
                    return true;
                });
            }
            updateOirtPreferences(driver, Storage.get(requireContext()).getRegion() == BandUtils.BAND_OIRT);
        }

        final Preference about = findPreference(KEY_ABOUT);
		if (about != null) {
			about.setOnPreferenceClickListener(this);
		}

		final Preference version = findPreference(KEY_INFO_VERSION);
		if (version != null) {
			version.setSummary(String.format(
					Locale.ENGLISH,
					"v%s (build %d / %s)",
					BuildConfig.VERSION_NAME,
					BuildConfig.VERSION_CODE,
					BuildConfig.BUILD_TYPE
			));
			version.setOnPreferenceClickListener(this);
		}
	}

    private void updateOirtPreferences(final TunerDriver driver, final boolean oirt) {
        final ListPreference spacing = findPreference(Storage.Key.TUNER_SPACING);
        if (spacing != null) {
            spacing.setEnabled(!oirt);
            if (oirt) {
                spacing.setSummary(R.string.pref_tuner_oirt_spacing_summary);
            } else {
                spacing.setSummaryProvider(ListPreference.SimpleSummaryProvider.getInstance());
            }
        }

        final SwitchPreferenceCompat stereo = findPreference(Storage.Key.TUNER_STEREO);
        if (stereo != null) {
            stereo.setEnabled(!oirt && driver.supportsStereoDetection());
            stereo.setSummary(oirt ? getString(R.string.pref_tuner_oirt_stereo_summary) : null);
        }

        final SwitchPreferenceCompat autoAf = findPreference(Storage.Key.RDS_AUTO_AF);
        if (autoAf != null) {
            autoAf.setEnabled(!oirt && driver.supportsAutoAf());
            autoAf.setSummary(oirt ? getString(R.string.pref_tuner_oirt_af_summary) : null);
        }
    }

    private void disableUnsupportedPreference(@Nullable final Preference preference) {
		if (preference == null) {
			return;
		}
		preference.setEnabled(false);
		if (preference instanceof TwoStatePreference) {
			final TwoStatePreference twoState = (TwoStatePreference) preference;
			twoState.setSummaryOn(R.string.pref_not_supported_by_device);
			twoState.setSummaryOff(R.string.pref_not_supported_by_device);
		} else {
			preference.setSummaryProvider(null);
			preference.setSummary(R.string.pref_not_supported_by_device);
		}
	}

	/** Requests microphone access before enabling persistent pre-roll capture. */
	private void enablePreRoll(final SwitchPreferenceCompat preference) {
		if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
			setPreRollEnabled(preference);
			return;
		}

		requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_RECORD_AUDIO_FOR_PRE_ROLL);
	}

	/** Persists the enabled preference and synchronizes the visible switch. */
	private void setPreRollEnabled(final SwitchPreferenceCompat preference) {
		preference.setChecked(true);
	}

	@Override
	public void onRequestPermissionsResult(
			final int requestCode,
			@NonNull final String[] permissions,
			@NonNull final int[] grantResults
	) {
		if (requestCode == REQUEST_RECORD_AUDIO_FOR_PRE_ROLL) {
			final SwitchPreferenceCompat preference = findPreference(Storage.Key.RECORDING_SAVE_PAST);
			if (
					grantResults.length > 0 &&
					grantResults[0] == PackageManager.PERMISSION_GRANTED &&
					preference != null
			) {
				setPreRollEnabled(preference);
			} else {
				Toast.makeText(requireContext(), R.string.record_permissions_required, Toast.LENGTH_LONG).show();
			}
			return;
		}

		super.onRequestPermissionsResult(requestCode, permissions, grantResults);
	}

	@Override
	public boolean onPreferenceClick(@NonNull final Preference preference) {
		if (KEY_ABOUT.equals(preference.getKey())) {
			startActivity(new Intent(requireContext(), AboutActivity.class));
			return true;
		}
		if (KEY_INFO_VERSION.equals(preference.getKey())) {
			checkVersion();
			return true;
		}
		return false;
	}

	private void checkVersion() {
		final Context ctx = getContext();
		mProgress = ProgressDialog.create(ctx).text(R.string.pref_version_check_progress).show();
		fetch("https://rfm.velu.ga/app_version.json", new Utils.FetchCallback() {
			@Override
			public void onSuccess(final JSONObject json) {
				mProgress.hide();

				final JSONObject latest = json.optJSONObject("latest");

				if (latest == null) {
					Toast.makeText(ctx, "err", Toast.LENGTH_SHORT).show();
					return;
				}

				final boolean isFresh = latest.optInt("build") <= BuildConfig.VERSION_CODE;

				final String title;
				final String content;

				if (isFresh) {
					title = PreferencesFragment.this.getString(R.string.pref_version_check_fresh_title);
					content = PreferencesFragment.this.getString(R.string.pref_version_check_fresh_content);
				} else {
					title = PreferencesFragment.this.getString(R.string.pref_version_check_need_update_title);
					content = PreferencesFragment.this.getString(
							R.string.pref_version_check_need_update_content,
							latest.optString("version"),
							latest.optInt("build"),
							BuildConfig.VERSION_NAME,
							BuildConfig.VERSION_CODE,
							latest.optString("changelog", "< not specified >")
					);
				}

				final MaterialAlertDialogBuilder ab = new MaterialAlertDialogBuilder(Objects.requireNonNull(ctx));
				ab.setTitle(title).setMessage(content);

				if (!isFresh) {
					ab.setPositiveButton(R.string.pref_version_check_need_update_ok, (dialog, which) -> {
						final Intent intent = new Intent(Intent.ACTION_VIEW);
						intent.setData(Uri.parse(latest.optString("url")));
						PreferencesFragment.this.startActivity(intent);
					});
				}

				ab.setNegativeButton(android.R.string.cancel, (dialog, which) -> dialog.cancel());

				ab.create().show();
			}

			@Override
			public void onError(final Throwable exception) {
				mProgress.hide();

				Toast.makeText(getContext(), getString(R.string.pref_version_check_error, exception.getMessage()), Toast.LENGTH_LONG).show();
			}
		});
	}
}
