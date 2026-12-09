package com.chargingdisplay.display

import android.content.Context
import com.dexadvanced.shizuku.BilingualMessages

fun chargingMessage(context: Context, message: String): String =
    BilingualMessages.localize(context, R.raw.charging_messages, message)
