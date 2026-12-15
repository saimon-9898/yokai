package org.skepsun.kototoro.aiagent.ui

import android.os.Bundle
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.unit.dp
import dagger.hilt.android.AndroidEntryPoint
import org.skepsun.kototoro.core.ui.BaseComposeActivity

@AndroidEntryPoint
class AiAssistantActivity : BaseComposeActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setComposeContent {
            AiAssistantRoute(contentPadding = PaddingValues(0.dp))
        }
    }
}
