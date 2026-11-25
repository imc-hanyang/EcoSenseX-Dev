package com.example.healthdatacollector.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.healthdatacollector.R

/** The launcher icon drawn in-app from its two vector layers (adaptive icons can't be painted directly). */
@Composable
fun AppLogo(modifier: Modifier = Modifier, size: Dp = 88.dp) {
    Box(modifier.size(size).clip(CircleShape)) {
        Image(painterResource(R.drawable.ic_launcher_background), contentDescription = null, modifier = Modifier.fillMaxSize())
        Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = "Health Data Collector logo",
            modifier = Modifier.fillMaxSize())
    }
}
