// SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
package org.kde.kdeconnect.plus;

/** Callback for shell-side clipboard changes. */
interface IClipboardWatcher {
    // oneway: a frozen app must never block the shell-side watcher thread, and a
    // listener exception in the app must not be reported as a dead watcher.
    oneway void onClipboardChanged(String text);
}
