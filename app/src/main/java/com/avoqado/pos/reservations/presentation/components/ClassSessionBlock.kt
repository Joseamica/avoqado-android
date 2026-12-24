package com.avoqado.pos.reservations.presentation.components

import com.avoqado.pos.designsystem.theme.LocalEsOscuro
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Group
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.ClassSessionBorder
import com.avoqado.pos.designsystem.theme.ClassSessionContainerDark
import com.avoqado.pos.designsystem.theme.ClassSessionContainerLight
import com.avoqado.pos.designsystem.theme.ClassSessionContent
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.reservations.data.model.ClassSessionStatus

@Composable
fun ClassSessionBlock(
    session: ClassSession,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = if (LocalEsOscuro.current) ClassSessionContainerDark else ClassSessionContainerLight
    val fg = ClassSessionContent
    val remaining = (session.capacity - session.asistentes).coerceAtLeast(0)
    // Una clase cancelada se ve atenuada y tachada, como en el DASHBOARD, y sin el cupo: el título tachado se queda con todo
    // el renglón. «Cancelada» va en el segundo renglón y se ve donde la tarjeta tiene lugar para él,
    // igual que hoy «Lleno», los cupos o la duración; en una tarjeta corta o angosta lo dicen la atenuación y el título
    // tachado (hz:3306cf47:D1).
    val cancelled = session.status == ClassSessionStatus.CANCELLED

    Column(
        modifier = modifier
            .alpha(if (cancelled) 0.6f else 1f)
            .background(bg, RoundedCornerShape(6.dp))
            .border(1.dp, ClassSessionBorder, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = session.title,
                style = MaterialTheme.typography.labelMedium,
                color = fg,
                fontWeight = FontWeight.SemiBold,
                textDecoration = if (cancelled) TextDecoration.LineThrough else null,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            if (!cancelled) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Group,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(12.dp),
                    )
                    Text(
                        text = "${session.asistentes}/${session.capacity}",
                        style = MaterialTheme.typography.labelSmall,
                        color = fg,
                        maxLines = 1,
                    )
                }
            }
        }
        val hint = when {
            cancelled -> "Cancelada"
            session.isFull -> "Lleno"
            remaining == 1 -> "1 cupo"
            remaining <= 3 -> "$remaining cupos"
            else -> "${session.duration} min"
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = hint,
                style = MaterialTheme.typography.labelSmall,
                color = fg.copy(alpha = 0.88f),
                maxLines = 1,
            )
            Spacer(Modifier.weight(1f))
        }
    }
}
