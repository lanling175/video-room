package com.videoroom.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.videoroom.core.EmojiCatalog

/**
 * Tapping an emoji hands the raw cluster back to the caller, which owns the text field value.
 * Rendered as plain clickable boxes so it works identically in the phone panel and the fullscreen overlay.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EmojiPicker(onPick: (String) -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, tonalElevation = 3.dp) {
        Column(Modifier.heightIn(max = 190.dp).verticalScroll(rememberScrollState()).padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            EmojiCatalog.groups.forEach { group ->
                Text(group.name, style = MaterialTheme.typography.labelSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    group.emoji.forEach { emoji ->
                        Box(Modifier.size(36.dp).clickable { onPick(emoji) }, contentAlignment = Alignment.Center) {
                            Text(emoji, fontSize = 22.sp, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        }
    }
}
