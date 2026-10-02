package com.example.obdaiscanner

import android.content.Context
import android.widget.ArrayAdapter

/** Адаптеры Spinner со светлым текстом на тёмном фоне. */
object SpinnerAdapters {
    fun <T> of(context: Context, items: List<T>): ArrayAdapter<T> =
        ArrayAdapter(context, R.layout.item_spinner, items).also {
            it.setDropDownViewResource(R.layout.item_spinner_dropdown)
        }
}
