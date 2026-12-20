package com.grayvines.roche.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.ui.theme.LocalRocheColors

@Composable
internal fun RocheTabLoadingState(
    label: String,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    Box(
        modifier = modifier.fillMaxSize().padding(32.dp).testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(22.dp),
                strokeWidth = 2.dp,
                color = colors.accentBlue,
            )
            Text(
                text = label,
                color = colors.textMuted,
                fontSize = 14.sp,
                fontWeight = FontWeight.Normal,
            )
        }
    }
}

@Composable
internal fun RocheCardLoadingState(
    label: String,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 16.dp).testTag(testTag),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
            color = colors.accentBlue,
        )
        Text(
            text = label,
            color = colors.textMuted,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Normal,
        )
    }
}
