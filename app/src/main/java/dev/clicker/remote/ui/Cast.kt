package dev.clicker.remote.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.clicker.remote.RemoteController
import dev.clicker.remote.shows.TvMaze
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/** Actor photos, kept in memory while the app runs (they're small). */
private object PhotoCache {
    val cache = LruCache<String, Bitmap>(120)

    fun load(url: String): Bitmap? {
        cache.get(url)?.let { return it }
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 5000; conn.readTimeout = 8000
        return try {
            conn.inputStream.use { BitmapFactory.decodeStream(it) }?.also { cache.put(url, it) }
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }
}

@Composable
private fun Photo(url: String?, size: Int) {
    val bitmap by produceState(url?.let { PhotoCache.cache.get(it) }, url) {
        if (value == null && url != null) value = withContext(Dispatchers.IO) { PhotoCache.load(url) }
    }
    Box(Modifier.size(size.dp).clip(CircleShape).background(Color(0x33FFFFFF)), contentAlignment = Alignment.Center) {
        val b = bitmap
        if (b != null) {
            Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Icon(Icons.Default.Person, null, Modifier.size((size / 2).dp), tint = Color(0x99FFFFFF))
        }
    }
}

/** A sideways row of faces; tapping one opens that person's other shows. */
@Composable
fun CastRow(title: String, cast: List<TvMaze.CastMember>, onPerson: (TvMaze.CastMember) -> Unit) {
    if (cast.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title.uppercase(), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xCCFFFFFF))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(cast, key = { it.personId }) { member ->
                Column(
                    Modifier.width(76.dp).clickable { onPerson(member) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Photo(member.photoUrl, 64)
                    Text(
                        member.name, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                    )
                    member.character?.let {
                        Text(it, fontSize = 10.sp, color = Color(0x99FFFFFF), maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

/** One actor: their photo and every show they've been in, each opening its own page. */
@Composable
fun PersonScreen(member: TvMaze.CastMember, controller: RemoteController, onShow: (Int) -> Unit, onBack: () -> Unit) {
    var credits by remember(member.personId) { mutableStateOf<List<TvMaze.Credit>?>(null) }
    var error by remember(member.personId) { mutableStateOf(false) }
    LaunchedEffect(member.personId) {
        runCatching { controller.shows.credits(member.personId) }.onSuccess { credits = it }.onFailure { error = true }
    }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text(member.name, Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1)
        }
        Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Photo(member.photoUrl, 84)
            member.character?.let {
                Text("Plays $it here", Modifier.padding(start = 12.dp), fontSize = 14.sp, color = Color(0xCCFFFFFF))
            }
        }
        val list = credits
        when {
            error -> Text("Couldn't load their shows. Is the remote online?", color = Color(0xFFEF9A9A))
            list == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else -> LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val main = list.filterNot { it.guest }
                val guest = list.filter { it.guest }
                if (main.isNotEmpty()) item { Text("SHOWS (${main.size})", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xCCFFFFFF)) }
                items(main, key = { "m${it.show.id}" }) { credit -> CreditRow(credit, controller) { onShow(credit.show.id) } }
                if (guest.isNotEmpty()) item { Text("GUEST SPOTS (${guest.size})", Modifier.padding(top = 8.dp), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xCCFFFFFF)) }
                items(guest, key = { "g${it.show.id}" }) { credit -> CreditRow(credit, controller) { onShow(credit.show.id) } }
                item { Text("Cast data from TVmaze.com", Modifier.fillMaxWidth().padding(8.dp), fontSize = 10.sp, color = Color(0x99FFFFFF)) }
            }
        }
    }
}

@Composable
private fun CreditRow(credit: TvMaze.Credit, controller: RemoteController, onClick: () -> Unit) {
    val show = credit.show
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0x55000000)).clickable(onClick = onClick).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Poster(show.id, show.posterUrl) { controller.shows.poster(show) }
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(show.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val line = listOfNotNull(credit.character?.let { "as $it" }, show.year, show.network).joinToString(" · ")
            if (line.isNotEmpty()) Text(line, fontSize = 12.sp, color = Color(0xCCFFFFFF), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
