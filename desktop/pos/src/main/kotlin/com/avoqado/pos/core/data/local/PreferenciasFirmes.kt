package com.avoqado.pos.core.data.local

import android.content.Context
import android.content.SharedPreferences

/** En escritorio, `PreferenciasEnArchivo.commit()` ya espera al disco (hz:f04f51bf:D6). */
fun SharedPreferences.firmes(@Suppress("UNUSED_PARAMETER") context: Context): SharedPreferences = this
