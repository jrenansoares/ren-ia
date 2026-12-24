package br.com.projetoia.app.ui.theme

import android.content.Context
import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import br.com.projetoia.app.data.datastore.ChatFontFamily
import br.com.projetoia.app.data.datastore.DisplaySetting
import java.io.File

val LocalChatFontFamily = staticCompositionLocalOf<FontFamily?> { null }

@Composable
fun ChatFontProvider(
    displaySetting: DisplaySetting,
    content: @Composable () -> Unit,
) {
    val fontFamily = rememberChatFontFamily(displaySetting)
    CompositionLocalProvider(LocalChatFontFamily provides fontFamily) {
        content()
    }
}

@Composable
fun rememberChatFontFamily(displaySetting: DisplaySetting): FontFamily {
    val context = LocalContext.current
    return remember(displaySetting.chatFontFamily, displaySetting.chatCustomFontPath) {
        displaySetting.resolveChatFontFamily(context)
    }
}

fun DisplaySetting.resolveChatFontFamily(@Suppress("UNUSED_PARAMETER") context: Context): FontFamily =
    when (chatFontFamily) {
        ChatFontFamily.DEFAULT -> RenSansFontFamily
        ChatFontFamily.SERIF -> FontFamily.Serif
        ChatFontFamily.MONOSPACE -> JetbrainsMono
        ChatFontFamily.CUSTOM -> {
            val file = chatCustomFontPath.takeIf { it.isNotBlank() }?.let(::File)
            if (file != null && file.isFile && file.canRead()) {
                runCatching { FontFamily(Typeface.createFromFile(file)) }.getOrDefault(RenSansFontFamily)
            } else {
                RenSansFontFamily
            }
        }
    }
