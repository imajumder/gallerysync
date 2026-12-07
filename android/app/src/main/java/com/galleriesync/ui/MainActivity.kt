package com.galleriesync.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.galleriesync.core.PROTOCOL_VERSION

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { Placeholder(protocolVersion = PROTOCOL_VERSION) }
            }
        }
    }
}

@Composable
private fun Placeholder(protocolVersion: Int) {
    Column(Modifier.padding(24.dp)) {
        Text("GallerySync", style = MaterialTheme.typography.headlineMedium)
        Text("Protocol v$protocolVersion", style = MaterialTheme.typography.bodyMedium)
    }
}
