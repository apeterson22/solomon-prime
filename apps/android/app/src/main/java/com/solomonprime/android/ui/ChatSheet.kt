package com.solomonprime.android.ui

import androidx.compose.runtime.Composable
import com.solomonprime.android.MainViewModel
import com.solomonprime.android.ui.chat.ChatSheetContent

@Composable
fun ChatSheet(viewModel: MainViewModel) {
  ChatSheetContent(viewModel = viewModel)
}
