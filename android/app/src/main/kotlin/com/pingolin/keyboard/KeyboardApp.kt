// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import android.app.Application

class KeyboardApp : Application() {
    override fun onCreate() {
        super.onCreate()
        EngineLibrary.choose()
    }
}
