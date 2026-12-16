package com.videoroom.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.videoroom.core.CommentKind
import com.videoroom.core.MAX_CHAT_LENGTH
import com.videoroom.core.MAX_DANMAKU_LENGTH
import com.videoroom.core.RoomConversation
import com.videoroom.core.insertEmoji

@Composable
internal fun ChatPanel(conversation: RoomConversation, ui: RoomUi, controller: RoomController,
                       modifier: Modifier = Modifier, onClose: (() -> Unit)? = null) {
    val draft = ui.messageDraft
    val danmaku = ui.messageKind == CommentKind.DANMAKU
    val list = rememberLazyListState()
    val messages = remember(conversation) { (conversation.chat + conversation.danmaku).sortedBy { it.sequence } }
    val limit = if (danmaku) MAX_DANMAKU_LENGTH else MAX_CHAT_LENGTH
    val canSend = ui.messagingReady && !ui.busy && !ui.sendingMessage && draft.isNotBlank() && draft.length <= limit
    fun send() { if (canSend) controller.sendComment(draft, ui.messageKind) }
    LaunchedEffect(messages.lastOrNull()?.id) {
        if (messages.isNotEmpty()) list.animateScrollToItem(messages.lastIndex)
    }

    // Selection has to live here: only the text field knows the caret, and emoji must land at the caret.
    var field by remember { mutableStateOf(TextFieldValue(draft)) }
    var emojiPanel by remember { mutableStateOf(false) }
    var emojiNote by remember { mutableStateOf<String?>(null) }
    // Adopt external edits (send clears the draft, reconnect rewrites it) without fighting local typing.
    LaunchedEffect(draft) {
        if (field.text != draft) field = TextFieldValue(draft, TextRange(draft.length))
    }
    LaunchedEffect(danmaku) { emojiNote = null }

    Surface(modifier, shape = MaterialTheme.shapes.medium, tonalElevation = 6.dp) {
        Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("聊天与弹幕", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (onClose != null) TextButton(onClose) { Text("关闭") }
            }
            LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(5.dp)) {
                if (messages.isEmpty()) item { Text("聊聊正在看的视频…", style = MaterialTheme.typography.bodySmall) }
                items(messages, key = { it.id }) { message ->
                    val prefix = if (message.kind == CommentKind.DANMAKU) "[弹幕] " else ""
                    Text("$prefix${message.senderName}：${message.text}", style = MaterialTheme.typography.bodySmall)
                }
            }
            ui.messageProblem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton({ controller.updateMessageKind(CommentKind.CHAT) }) { Text(if (danmaku) "聊天" else "✓ 聊天") }
                TextButton({ controller.updateMessageKind(CommentKind.DANMAKU) }) { Text(if (danmaku) "✓ 弹幕" else "弹幕") }
                Text("${draft.length}/$limit", style = MaterialTheme.typography.labelSmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(value = field, onValueChange = { updated ->
                    field = updated
                    controller.updateMessageDraft(updated.text)
                    emojiNote = null
                }, singleLine = true,
                    modifier = Modifier.weight(1f), isError = draft.length > limit,
                    placeholder = { Text(if (danmaku) "发送到视频当前进度" else "发送房间消息") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() }))
                TextButton({ emojiPanel = !emojiPanel }, modifier = Modifier.semantics {
                    contentDescription = if (emojiPanel) "收起表情" else "插入表情"
                }) { Text(if (emojiPanel) "收起" else "😊") }
                Button(onClick = { send() }, enabled = canSend) { Text(if (ui.sendingMessage) "发送中" else "发送") }
            }
            emojiNote?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall) }
            if (emojiPanel) EmojiPicker(onPick = { emoji ->
                val result = insertEmoji(field.text, emoji, field.selection.start, field.selection.end, limit)
                if (result.inserted) {
                    field = TextFieldValue(result.text, TextRange(result.cursor))
                    controller.updateMessageDraft(result.text)
                    emojiNote = null
                } else {
                    emojiNote = "${if (danmaku) "弹幕" else "聊天"}最多 $limit 个字符，这个表情放不下了"
                }
            })
        }
    }
}
