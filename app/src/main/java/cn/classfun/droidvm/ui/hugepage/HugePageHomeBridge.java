// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright DroidVM contributors
// Additional permissions apply; see ADDITIONAL-PERMISSIONS in the repository root.
package cn.classfun.droidvm.ui.hugepage;

import androidx.annotation.Nullable;

/**
 * Home-screen entry point into the huge-page settings model.
 *
 * <p>The home card's acquire action used to write a fixed {@code pool_want=2048}
 * and trigger one fill. That is not the same thing as the settings page's
 * Save + Enable: it neither persists the requested target nor loads the module
 * when it is absent, and it cannot clear an existing target. This bridge makes
 * the home action go through the same model as {@link HugePageActivity}: save
 * the requested target, load the module when needed, then start one fill if the
 * pool is still short.</p>
 */
public final class HugePageHomeBridge {
    private HugePageHomeBridge() {
    }

    /**
     * Persist {@code pages} as the pool target, enable/load the module if
     * needed, and kick one fill when the loaded module reports a deficit.
     *
     * @return {@code null} on success, otherwise a short reason for the toast.
     */
    @Nullable
    public static String saveAndEnable(long pages) {
        if (pages <= 0) return "invalid page count";
        var model = new HugePageModel();
        // -1 leaves the app-owned CMA keys untouched; the settings page owns that switch.
        var saved = model.saveTargets(pages, -1);
        if (!saved.ok())
            return saved.detail != null ? saved.detail : "failed to save the pool target";
        var enabled = model.setRuntimeEnabled(true);
        if (!enabled.ok())
            return enabled.detail != null ? enabled.detail : "failed to load the huge-page module";
        var snapshot = model.state();
        if (snapshot.loaded && snapshot.deficit > 0)
            model.acquire(snapshot.cmaActive() ? 3 : 1);
        return null;
    }
}
