package id.neotica.removify.platform

import androidx.compose.runtime.Composable

@Composable
expect fun rememberMediaDeleteLauncher(onResult: (Boolean) -> Unit): (List<String>) -> Unit
