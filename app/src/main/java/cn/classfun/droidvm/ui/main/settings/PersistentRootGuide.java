// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright DroidVM contributors
// Additional permissions apply; see ADDITIONAL-PERMISSIONS in the repository root.
package cn.classfun.droidvm.ui.main.settings;

import android.content.Context;
import android.content.Intent;

import androidx.annotation.NonNull;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import cn.classfun.droidvm.R;
import cn.classfun.droidvm.ui.hugepage.HugePageActivity;

/** Shared persistent-root explanation used by the home warning and the settings row. */
public final class PersistentRootGuide {
    private PersistentRootGuide() {
    }

    public static void show(@NonNull Context ctx) {
        new MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.persistent_root_guide_title)
            .setMessage(R.string.persistent_root_guide_message)
            .setPositiveButton(R.string.persistent_root_guide_open, (dialog, which) ->
                ctx.startActivity(new Intent(ctx, HugePageActivity.class)))
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }
}
