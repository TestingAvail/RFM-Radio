package com.vlad805.fmradio.enums;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * Navigation action triggered by previous/next controls (notification arrows,
 * homescreen widget arrows, or headset media keys).
 */
public enum ButtonAction {
	STEP("step"),
	SEEK("seek"),
	FAVORITES("favorites");

	private final String mPreferenceValue;

	ButtonAction(@NonNull final String preferenceValue) {
		mPreferenceValue = preferenceValue;
	}

	@NonNull
	public String getPreferenceValue() {
		return mPreferenceValue;
	}

	@NonNull
	public static ButtonAction fromPreferenceValue(@Nullable final String raw) {
		if (raw == null) {
			return SEEK;
		}

		final String normalized = raw.trim().toLowerCase(Locale.US);

		switch (normalized) {
			case "step": {
				return STEP;
			}

			case "favorites": {
				return FAVORITES;
			}

			case "seek":
			default: {
				return SEEK;
			}
		}
	}
}
