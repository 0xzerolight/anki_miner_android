package com.ankiminer.android.ui.navigation

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.ankiminer.android.R
import com.ankiminer.android.ui.theme.LargeFontScale

/**
 * Single app-bar treatment for main destinations, setup, and legal sub-screens.
 * Back affordance is present only when [onNavigateBack] is supplied.
 *
 * At large text one title line cut the page's only name, so the title takes two smaller lines and
 * the bar grows to hold them.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppChrome(
    title: String,
    modifier: Modifier = Modifier,
    titleModifier: Modifier = Modifier,
    onNavigateBack: (() -> Unit)? = null,
) {
    val density = LocalDensity.current
    val largeText = density.fontScale >= LargeFontScale
    val typography = MaterialTheme.typography
    val titleStyle = if (largeText) typography.titleMedium else typography.titleLarge
    val defaultHeight = TopAppBarDefaults.TopAppBarExpandedHeight
    TopAppBar(
        title = {
            Text(
                text = title,
                modifier = titleModifier.semantics { heading() },
                maxLines = if (largeText) 2 else 1,
                overflow = TextOverflow.Ellipsis,
                style = titleStyle,
            )
        },
        modifier = modifier,
        navigationIcon = {
            if (onNavigateBack != null) {
                IconButton(onClick = onNavigateBack) {
                    Icon(
                        painter = painterResource(R.drawable.ic_nav_back),
                        contentDescription =
                            androidx.compose.ui.res.stringResource(R.string.navigate_back),
                    )
                }
            }
        },
        expandedHeight =
            if (largeText) {
                maxOf(defaultHeight, with(density) { titleStyle.lineHeight.toDp() } * 2)
            } else {
                defaultHeight
            },
        colors =
            TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surface,
                scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
            ),
    )
}
