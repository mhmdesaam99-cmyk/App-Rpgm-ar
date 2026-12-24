package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import com.example.ui.MainScreen
import com.example.ui.TranslatorViewModel
import com.example.ui.theme.RpgmTranslatorTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )

        val viewModel = ViewModelProvider(
            this,
            TranslatorViewModel.Factory(applicationContext)
        )[TranslatorViewModel::class.java]

        setContent {
            RpgmTranslatorTheme {
                MainScreen(viewModel = viewModel)
            }
        }
    }
}
