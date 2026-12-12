package com.digitalbalance.app.ui.screens.verification

import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavController
import com.digitalbalance.app.ui.screens.childmode.RestrictionOverlayActivity

@Composable
fun AdultVerificationScreen(navController: NavController) {
    val context = LocalContext.current

    LaunchedEffect(Unit) {
        val intent = Intent(context, RestrictionOverlayActivity::class.java).apply {
            putExtra("BLOCKED_PACKAGE_NAME", "com.google.android.youtube")
        }
        context.startActivity(intent)
        navController.popBackStack()
    }

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        CircularProgressIndicator()
    }
}
