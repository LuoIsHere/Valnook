package dev.valnook.designsystem

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** A shared, scrollable record layout; feature modules supply values and actions. */
/**
 * [title] heads the page; null when the top bar already names it, so the name is not shown twice. [extraRow] goes
 * under the rows in the same card, for a value that is not plain text.
 */
@Composable fun RecordDetailLayout(title:String?,rows:List<Pair<String,String>>,extraRow:(@Composable ()->Unit)?=null,
    actions:@Composable ColumnScope.()->Unit) {
    LazyColumn(Modifier.fillMaxSize(),contentPadding=pageContentPadding(),verticalArrangement=Arrangement.spacedBy(Space.md)) {
        if(title!=null)item{Text(title,style=MaterialTheme.typography.titleLarge)}
        item {
            GlassCard {
            Column(Modifier.fillMaxWidth().padding(horizontal = Space.cardInset, vertical = Space.xs)) {
                rows.forEachIndexed {index,(label,value)->
                    DetailRow(label,value)
                    if(index<rows.lastIndex||extraRow!=null)HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
                }
                extraRow?.invoke()
            }
            }
        }
        item{Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(Space.sm),content=actions)}
    }
}
