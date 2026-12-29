package com.kairos.michael.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kairos.michael.R
import com.kairos.michael.ui.components.MirrorBrandEmblem
import com.kairos.michael.ui.components.PrimaryActionButton
import com.kairos.michael.ui.components.SecondaryActionButton
import com.kairos.michael.ui.theme.IndigoContainer
import com.kairos.michael.ui.theme.IndigoGlow
import com.kairos.michael.ui.theme.SlateBorder

@Composable
fun LockScreen(
    modifier: Modifier = Modifier,
    isBusy: Boolean,
    errorMessage: String?,
    isDeviceSecure: Boolean,
    onUnlockClick: () -> Unit,
    onBypassWhenNoDeviceLock: () -> Unit
) {
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 28.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(contentAlignment = Alignment.Center) {
            Image(
                painter = painterResource(id = R.drawable.art_vault_arch),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .size(230.dp)
                    .alpha(0.92f)
            )
            MirrorBrandEmblem(size = 86.dp, animatePulse = true)
        }

        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Michael",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "A quiet, private mirror of how you think.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(14.dp))
        Row(
            modifier = Modifier
                .background(IndigoContainer.copy(alpha = 0.7f), RoundedCornerShape(20.dp))
                .border(1.dp, SlateBorder, RoundedCornerShape(20.dp))
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                painter = painterResource(id = R.drawable.ic_shield_lock),
                contentDescription = null,
                tint = IndigoGlow,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = if (isDeviceSecure) {
                    "Keystore encrypted  •  Offline vault"
                } else {
                    "Offline vault  •  Set a phone PIN for hardware lock"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(34.dp))

        if (isBusy) {
            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        } else if (isDeviceSecure) {
            PrimaryActionButton(
                text = "Unlock Vault",
                onClick = onUnlockClick,
                modifier = Modifier.fillMaxWidth()
            )
        } else {
            Text(
                text = "No phone PIN/biometric lock detected. Add one in Android Settings for full hardware protection.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(14.dp))
            SecondaryActionButton(
                text = "Open Vault Anyway",
                onClick = onBypassWhenNoDeviceLock,
                modifier = Modifier.fillMaxWidth()
            )
        }

        if (!errorMessage.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = errorMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center
            )
        }
    }
}
