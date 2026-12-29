package com.ecency.app.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardCapitalization

/**
 * Text people write as sentences (a reply, a wave, a chat message, a title, a summary): the keyboard starts each
 * sentence with a capital letter, as RN's TextInput did by default (autoCapitalize "sentences"). Compose asks for
 * nothing unless told. Names, tags, searches, amounts and keys keep their own options.
 */
val ProseKeyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)

/**
 * Account names, permlinks and searches by name: the keyboard neither corrects nor capitalizes what is typed (RN
 * `autoCorrect={false}`), as a corrected name can be somebody else's account. Compose lets it correct unless told.
 */
val NameKeyboard = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false)
