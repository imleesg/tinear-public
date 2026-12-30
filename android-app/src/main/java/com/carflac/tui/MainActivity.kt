package com.carflac.tui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import java.io.File

private val bg=Color(0xff111113)
private val panel=Color(0xff19191d)
private val raised=Color(0xff292a32)
private val ink=Color(0xfff4f5f5)
private val dim=Color(0xffb9bac5)
private val mint=Color(0xffb8c7ff)
private val selected=Color(0xff252c43)
private val rounded=RoundedCornerShape(12.dp)
@OptIn(ExperimentalCoroutinesApi::class)
private val artIO=Dispatchers.IO.limitedParallelism(1)

class MainActivity:ComponentActivity(){
    private var screenActive by mutableStateOf(false)
    override fun onStop(){screenActive=false;super.onStop()}
    private var refresh by mutableIntStateOf(0)
    override fun onResume(){super.onResume();screenActive=true;refresh++}
    override fun onCreate(b:Bundle?){
        super.onCreate(b)
        startForegroundService(Intent(this,PlaybackService::class.java))
        setContent {
            MaterialTheme(colorScheme=darkColorScheme(primary=mint,onPrimary=bg,background=bg,surface=panel,onSurface=ink,surfaceVariant=raised,onSurfaceVariant=dim)){
                val access=remember(refresh){
                    if(Build.VERSION.SDK_INT>=30) Environment.isExternalStorageManager()
                    else checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)==0
                }
                if(access) Library(refresh,screenActive) else Box(Modifier.fillMaxSize().background(bg),contentAlignment=Alignment.Center){
                    Column(horizontalAlignment=Alignment.CenterHorizontally){
                        Text("로컬 음악 폴더를 읽으려면 저장소 접근을 허용하세요.",color=ink)
                        Button(onClick={
                            if(Build.VERSION.SDK_INT>=30) runCatching{
                                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                            }.onFailure{startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))}
                            else requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),1)
                        }){Text("저장소 권한 설정")}
                    }
                }
            }
        }
    }
    override fun onRequestPermissionsResult(code:Int,p:Array<String>,results:IntArray){
        super.onRequestPermissionsResult(code,p,results);refresh++
    }
}

private data class Track(val state:String="",val path:String="",val format:String="",val number:String="",val ms:Long=0,val total:Long=0){
    val file get()=File(path)
}
private fun status():Track{
    val a=NativeEngine.pollStatus().split('|',limit=8)
    return Track(a[0],a.getOrNull(7).orEmpty(),a[2],a[3],a[4].toLongOrNull()?:0,a[5].toLongOrNull()?:0)
}
private fun clock(ms:Long)="${ms/60000}:"+((ms/1000)%60).toString().padStart(2,'0')
@Composable private fun Line(s:String,mod:Modifier=Modifier,color:Color=ink,n:Int=16,bold:Boolean=false){
    Text(s,mod,color=color,fontSize=n.sp,fontWeight=if(bold)FontWeight.Bold else FontWeight.Normal,
        maxLines=1,overflow=TextOverflow.Ellipsis)
}
@Composable private fun Chip(label:String,action:()->Unit){
    Box(Modifier.height(48.dp).clip(CircleShape).clickable(onClick=action).padding(horizontal=10.dp),contentAlignment=Alignment.Center){
        Line(label,color=mint,n=13,bold=true)
    }
}
@Composable private fun Cover(tags:Tags,mod:Modifier){
    Box(mod.clip(RoundedCornerShape(20.dp)).background(Brush.linearGradient(listOf(Color(0xff343d61),Color(0xff22263a),Color(0xff151622)))),contentAlignment=Alignment.Center){
        val art=tags.art
        if(art!=null) Image(art.asImageBitmap(),"앨범 표지",Modifier.fillMaxSize(),contentScale=ContentScale.Fit)
        else Canvas(Modifier.fillMaxSize()){
            val r=size.minDimension*.407f
            drawCircle(Color(0xff0b1017),r)
            for(i in 8..21) drawCircle(Color(0xff26333f),r*i/22,style=Stroke(r*.007f))
            drawCircle(mint,r*.32f)
            drawCircle(bg,r*.067f)
            drawArc(Color.White.copy(.13f),211f,35f,true,center-Offset(r,r),androidx.compose.ui.geometry.Size(2*r,2*r))
        }
    }
}
@Composable private fun PlaybackDock(t: Track, tags: Tags, expand: () -> Unit, toggle: () -> Unit, next: () -> Unit) {
    val loaded = t.path.isNotEmpty()
    val progress = if (t.total > 0) (t.ms.toFloat() / t.total).coerceIn(0f, 1f) else 0f
    val playing = t.state == "PLAY"
    Column(Modifier.fillMaxWidth().clip(rounded).background(raised)) {
        Box(Modifier.fillMaxWidth().height(3.dp).background(panel)) {
            Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(mint))
        }
        Row(Modifier.fillMaxWidth().height(72.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).fillMaxHeight().clickable(onClick = expand),
                verticalAlignment = Alignment.CenterVertically) {
                Cover(tags, Modifier.size(48.dp))
                Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Line(tags.title.ifBlank { if (loaded) t.file.nameWithoutExtension else "재생할 곡을 선택하세요" },
                        n = 15, bold = true)
                    Line(tags.artist.ifBlank { if (loaded) t.format else "재생 화면 열기" }, color = dim, n = 12)
                }
            }
            IconButton(onClick = toggle, enabled = loaded) {
                Icon(painterResource(if (playing) R.drawable.ic_w_pause else R.drawable.ic_w_play),
                    if (playing) "일시정지" else "재생", Modifier.size(28.dp), mint)
            }
            IconButton(onClick = next, enabled = loaded) {
                Icon(painterResource(R.drawable.ic_w_next), "다음 곡", Modifier.size(25.dp), ink)
            }
        }
    }
}

@Composable private fun Player(t:Track,tags:Tags,mod:Modifier,compact:Boolean,expand:()->Unit,act:(()->Unit)->Unit,sideArt:Boolean=false){
    val loaded=t.path.isNotEmpty()
    val dsd=t.format.startsWith("DSD")
    val prefix=if(dsd)"" else "FLAC   "
    val title=tags.title.ifEmpty{if(loaded)t.file.nameWithoutExtension else "재생할 곡을 선택하세요"}
    val artist=listOf(tags.artist,tags.album).filter{it.isNotBlank()}.joinToString("  ·  ").ifBlank{if(loaded)t.file.parentFile?.name.orEmpty() else "내부 저장소  /  USB"}
    BoxWithConstraints(mod.clip(rounded).background(
        Brush.verticalGradient(listOf(Color(0xff202235), bg, bg))
    ).padding(horizontal = 18.dp, vertical = 14.dp)){
        val short=compact||maxHeight<380.dp
        val small=maxHeight<265.dp
        Column(Modifier.fillMaxSize(),horizontalAlignment=Alignment.CenterHorizontally){
            if(!small)Row(verticalAlignment=Alignment.CenterVertically){
                Line(when(t.state){"PLAY"->"●  NOW PLAYING";"PAUSE"->"Ⅱ  PAUSED";else->"TINEAR  /  LOCAL"},Modifier.weight(1f),mint,12,true)
                Line(if(loaded)t.number else "LOCAL",color=dim,n=13)
            }
            var drag by remember(t.path){mutableStateOf<Float?>(null)}
            val fraction=drag ?: if(t.total>0)(t.ms.toFloat()/t.total).coerceIn(0f,1f) else 0f
            @Composable fun SeekBar() = Row(Modifier.fillMaxWidth().height(40.dp),verticalAlignment=Alignment.CenterVertically){
                Line(clock(drag?.let{(it*t.total).toLong()}?:t.ms),color=dim,n=12)
                Slider(value=fraction,onValueChange={drag=it},enabled=loaded&&t.total>0,
                    modifier=Modifier.weight(1f).padding(horizontal=6.dp),
                    colors=SliderDefaults.colors(thumbColor=mint,activeTrackColor=mint,inactiveTrackColor=raised),
                    onValueChangeFinished={
                        drag?.let { pos->
                            val target=(pos*t.total).toLong().coerceIn(0L,(t.total-1).coerceAtLeast(0L))
                            act{NativeEngine.seek(t.path,target)}
                        }
                        drag=null
                    })
                Line(clock(t.total),color=dim,n=12)
            }
            if(sideArt)Column(Modifier.weight(1f).fillMaxWidth().clickable(onClick=expand),verticalArrangement=Arrangement.Center){
                Text(title,color=ink,fontSize=25.sp,fontWeight=FontWeight.Bold,maxLines=2,overflow=TextOverflow.Ellipsis)
                if(tags.artist.isNotBlank())Line(tags.artist,color=mint,n=18)
                Line(tags.album.ifBlank{t.file.parentFile?.name.orEmpty()},color=dim,n=16)
                if(loaded && dsd){
                    Line(t.format.substringBefore(" → ")+" · 1bit",color=mint,n=14)
                    Line(t.format.substringAfter(" → "),color=dim,n=14)
                }else if(loaded)Line(prefix+t.format.replace("/","  ·  "),Modifier.padding(top=8.dp),mint,14)
            }else if(short)Row(Modifier.weight(1f).fillMaxWidth().clickable(onClick=expand),verticalAlignment=Alignment.CenterVertically){
                Cover(tags,Modifier.widthIn(max=148.dp).fillMaxHeight().aspectRatio(1f,true))
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)){
                    Text(title,color=ink,fontSize=18.sp,fontWeight=FontWeight.SemiBold,maxLines=2,overflow=TextOverflow.Ellipsis)
                    Line(artist,color=dim,n=14)
                    if(loaded)Line(t.format.replace("/"," · "),color=mint,n=12)
                }
            }else{
                Box(Modifier.weight(1f).fillMaxWidth().padding(vertical=12.dp).clickable(onClick=expand),contentAlignment=Alignment.Center){
                    Cover(tags,Modifier.aspectRatio(1f,true))
                }
                SeekBar()
                Spacer(Modifier.height(6.dp))
                Text(title,color=ink,fontSize=24.sp,fontWeight=FontWeight.SemiBold,maxLines=2,overflow=TextOverflow.Ellipsis,textAlign=TextAlign.Center)
                Line(artist,color=dim,n=15)
                if(loaded)Line(prefix+t.format.replace("/","   ·   "),Modifier.padding(top=4.dp, bottom=10.dp),dim,12)
            }
            if (sideArt || short) SeekBar()
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly,verticalAlignment=Alignment.CenterVertically){
                @Composable fun Key(res:Int,label:String,primary:Boolean=false,run:()->Unit){
                    Box(Modifier.size(if(primary)64.dp else 48.dp).clip(CircleShape)
                        .background(if(primary)mint else Color.Transparent)
                        .clickable(enabled=loaded,onClick={act(run)}),contentAlignment=Alignment.Center){
                        Icon(painterResource(res),label,Modifier.size(30.dp),tint=if(primary)bg else if(loaded)ink else dim)
                    }
                }
                Key(R.drawable.ic_w_prev,"이전 곡"){diagnostic("ui_prev"); PlaybackService.control("prev")}
                Key(if(t.state=="PLAY")R.drawable.ic_w_pause else R.drawable.ic_w_play,if(t.state=="PLAY")"일시정지" else "재생",true){diagnostic("ui_togglePlayPause"); PlaybackService.control("toggle")}
                Key(R.drawable.ic_w_next,"다음 곡"){diagnostic("ui_next"); PlaybackService.control("next")}
                Key(R.drawable.ic_w_stop,"정지"){diagnostic("ui_stop"); PlaybackService.control("stop")}
            }
        }
    }
}

private data class QueueSnapshot(val revision:Long=-1L,val paths:List<String> = emptyList())
private fun readQueue():QueueSnapshot {
    val parts=NativeEngine.queueSnapshot().split('\u0000')
    return QueueSnapshot(parts.firstOrNull()?.toLongOrNull()?:-1L,parts.drop(1))
}

@Composable private fun Segment(text:String,active:Boolean,onClick:()->Unit,modifier:Modifier=Modifier) {
    Box(modifier.height(46.dp).clickable(onClick=onClick),contentAlignment=Alignment.Center) {
        Line(text,color=if(active)mint else dim,n=14,bold=active)
        if (active) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth(0.45f)
            .height(2.dp).background(mint))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@Composable private fun Library(refresh:Int,screenActive:Boolean){
    val ctx=LocalContext.current
    val prefs=remember{ctx.getSharedPreferences("library",0)}
    var boostDb by remember { mutableIntStateOf(prefs.getInt("output_boost_db", 0)) }
    var dir by rememberSaveable{mutableStateOf(prefs.getString("dir","").orEmpty())}
    var full by rememberSaveable{mutableStateOf(false)}
    var queueMode by rememberSaveable{mutableStateOf(false)}
    var reload by remember{mutableIntStateOf(0)}
    var focusTick by remember{mutableIntStateOf(0)}
    var t by remember{mutableStateOf(Track())}
    var queue by remember{mutableStateOf(QueueSnapshot())}
    var confirmClear by remember{mutableStateOf(false)}
    var showOptions by remember{mutableStateOf(false)}
    val scope=rememberCoroutineScope()
    val jobs=remember{Dispatchers.IO.limitedParallelism(1)}
    val folderList=rememberLazyListState()
    val queueList=rememberLazyListState()
    fun act(run:()->Unit){scope.launch(jobs){run()}}
    fun command(op:String,path:String="",index:Int=-1,showQueue:Boolean=false){
        scope.launch(jobs){
            val ok=runCatching{PlaybackService.control(op,path,index)}.getOrDefault(false)
            withContext(Dispatchers.Main){
                if(ok){
                    if(showQueue){queueMode=true;full=false;focusTick++}
                    when(op){
                        "append"->Toast.makeText(ctx,"대기열 끝에 추가했습니다",Toast.LENGTH_SHORT).show()
                        "play_next"->Toast.makeText(ctx,"현재 곡 다음에 추가했습니다",Toast.LENGTH_SHORT).show()
                    }
                }else Toast.makeText(ctx,"곡을 처리할 수 없습니다. 목록을 다시 확인하세요.",Toast.LENGTH_SHORT).show()
            }
        }
    }
    // Only read the complete queue when its revision changes and it is visible.
    // This avoids recreating a large list at every progress refresh.
    LaunchedEffect(screenActive,queueMode){
        if(!screenActive)return@LaunchedEffect
        while(isActive){
            val revision=queue.revision
            val (next,updated)=withContext(Dispatchers.IO){
                val n=status()
                val q=if(queueMode && NativeEngine.queueVersion()!=revision)readQueue() else null
                n to q
            }
            if(t.state!=next.state||t.path!=next.path)CarFlacWidget.refreshAll(ctx)
            t=next
            if(updated!=null)queue=updated
            delay(450)
        }
    }
    val path=t.path
    val tags=key(path){produceState(Tags(),path){value=withContext(artIO){loadTags(path)}}.value}
    var jump by remember{mutableStateOf("")}
    fun navigate(to:String,focus:String=""){
        dir=to;jump=focus;full=false;queueMode=false;reload++
        prefs.edit().putString("dir",to).apply()
    }
    fun up(){
        val parent=File(dir).parent.orEmpty()
        navigate(if(parent in listOf("/","/storage","/storage/emulated","/mnt/media_rw"))"" else parent,dir)
    }
    var previousPath by rememberSaveable{mutableStateOf("")}
    LaunchedEffect(path){
        if(path.isNotEmpty()){
            val nextDir=File(path).parent.orEmpty()
            if(previousPath.isEmpty() && t.state=="PLAY"){queueMode=true;focusTick++}
            if(previousPath.isNotEmpty() && dir==File(previousPath).parent && nextDir!=dir){
                dir=nextDir
                prefs.edit().putString("dir",dir).apply()
            }
            previousPath=path
        }
    }
    BackHandler(full||queueMode||dir.isNotEmpty()){
        if(full)full=false else if(queueMode)queueMode=false else up()
    }
    val recent=remember{linkedMapOf<String,List<Entry>>()}
    var stale by remember{mutableStateOf(false)}
    var entries by remember{mutableStateOf<List<Entry>?>(null)}
    var loading by remember{mutableStateOf(true)}
    LaunchedEffect(dir,reload,refresh){
        val root=dir
        val cached=recent[root]
        entries=cached
        loading=cached==null
        stale=false
        var data=withContext(Dispatchers.IO){browse(ctx,root)}
        if(root.isNotEmpty() && (data==null || (data.isEmpty() && !cached.isNullOrEmpty()))){
            stale=true
            for(ms in listOf(300L,900L,1800L)){
                diagnostic("folder_retry wait_ms=$ms cached=${cached?.size}")
                delay(ms)
                data=withContext(Dispatchers.IO){browse(ctx,root)}
                if(!data.isNullOrEmpty())break
            }
        }
        stale=data==null || (data.isEmpty() && !cached.isNullOrEmpty())
        if(!stale && data!=null){
            recent.remove(root)
            if(recent.size>=6)recent.remove(recent.keys.first())
            recent[root]=data
        }
        entries=if(stale)cached else data
        diagnostic("folder_result count=${data?.size} fallback=$stale cached=${cached?.size}")
        loading=false
        val current=entries
        if(!current.isNullOrEmpty()) {
            val playIndex=current.indexOfFirst{it.path==path}
            val jumpIndex=current.indexOfFirst{it.path==jump}
            folderList.scrollToItem(if(playIndex>=0 && jump.isEmpty())playIndex else jumpIndex.coerceAtLeast(0))
        }
        jump=""
    }
    @Composable fun FileRow(e:Entry,now:Boolean,allowAdd:Boolean,onPlay:()->Unit){
        var menu by remember(e.path){mutableStateOf(false)}
        val rowHeight = if (allowAdd) Modifier.height(64.dp) else Modifier.heightIn(min = 52.dp)
        Row(Modifier.fillMaxWidth().then(rowHeight)
            .padding(horizontal=8.dp,vertical=3.dp).clip(RoundedCornerShape(14.dp))
            .background(if(now)selected else Color.Transparent)
            .clickable(onClick=onPlay).padding(horizontal=14.dp, vertical=if (allowAdd) 0.dp else 5.dp),verticalAlignment=Alignment.CenterVertically){
            if(e.dir)Canvas(Modifier.size(24.dp)){
                val c=Color(0xffdec28f)
                drawRoundRect(c,Offset(0f,size.height*.27f),androidx.compose.ui.geometry.Size(size.width,size.height*.6f),androidx.compose.ui.geometry.CornerRadius(5f))
                drawRoundRect(c,Offset(0f,size.height*.14f),androidx.compose.ui.geometry.Size(size.width*.46f,size.height*.32f),androidx.compose.ui.geometry.CornerRadius(4f))
            }else Icon(painterResource(if(now&&t.state=="PLAY")R.drawable.ic_w_pause else R.drawable.ic_w_note),
                if(now)"현재 재생곡" else null,Modifier.size(24.dp),if(now)mint else dim)
            Column(Modifier.weight(1f).padding(horizontal=12.dp)){
                if (allowAdd) {
                    Line(if(e.dir)e.name else e.name.substringBeforeLast('.'),color=if(now)mint else ink,n=16,bold=now)
                } else {
                    Text(e.name, color = if (now) mint else ink, fontSize = 13.sp,
                        lineHeight = 16.sp, fontWeight = if (now) FontWeight.Bold else FontWeight.Normal)
                }
                if(!e.dir) Line(if(now)"현재 곡  ·  "+File(e.path).parentFile?.name.orEmpty()
                    else File(e.path).parentFile?.name.orEmpty(),color=dim,n=12)
            }
            if(e.dir)Line("›",color=dim,n=24)
            else {
                val kind=if(e.name.endsWith(".dsf",true))"DSD" else "FLAC"
                Line(kind,color=if(now)mint else dim,n=11,bold=true)
                if(allowAdd)Box{
                    Box(Modifier.size(44.dp).clip(CircleShape).clickable{menu=true}
                        .semantics{contentDescription="대기열에 추가"},contentAlignment=Alignment.Center){
                        Text("+",color=mint,fontSize=27.sp,fontWeight=FontWeight.Normal)
                    }
                    DropdownMenu(expanded=menu,onDismissRequest={menu=false}){
                        DropdownMenuItem(text={Text("다음 곡으로 추가")},onClick={menu=false;command("play_next",e.path)})
                        DropdownMenuItem(text={Text("대기열 끝에 추가")},onClick={menu=false;command("append",e.path)})
                    }
                }
            }
        }
    }
    @Composable fun FolderBrowser(mod:Modifier){
        Column(mod){
            Row(Modifier.fillMaxWidth().padding(horizontal=6.dp),verticalAlignment=Alignment.CenterVertically){
                if(dir.isNotEmpty())Chip("↑ 상위"){up()}
                Line(if(dir.isEmpty())"저장소" else File(dir).name,Modifier.weight(1f).padding(start=8.dp),ink,17,true)
                Chip("새로고침"){reload++}
            }
            if(stale && !entries.isNullOrEmpty())Line("목록 확인 불가 · 이전 목록 표시 중",Modifier.padding(start=12.dp),Color(0xffffca84),12)
            val rows=entries
            if(!loading&&rows!=null&&rows.isNotEmpty()){
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()){
                    val active=remember(rows,path){rows.indexOfFirst{it.path==path}}
                    // Identical row heights + symmetric padding make even first/last tracks centerable.
                    val inset=if(active>=0)((maxHeight-64.dp)/2).coerceAtLeast(0.dp)else 0.dp
                    LaunchedEffect(active,path,maxHeight,dir,focusTick){
                        if(active>=0)folderList.scrollToItem(active)
                    }
                    LazyColumn(Modifier.fillMaxSize(),state=folderList,contentPadding=PaddingValues(vertical=inset)){
                        items(rows,key={it.path}){e->
                            FileRow(e,e.path==path,true){
                                if(e.dir)navigate(e.path) else command("file",e.path,showQueue=true)
                            }
                        }
                    }
                }
            }else Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center){
                Text(when{loading->"폴더 읽는 중…";rows==null->"폴더 접근 불가 · 저장소를 확인하세요";else->"하위 폴더나 FLAC 또는 DSF 파일이 없습니다"},color=dim,fontSize=14.sp)
            }
        }
    }
    @Composable fun QueueBrowser(mod:Modifier){
        Column(mod){
            Row(Modifier.fillMaxWidth().padding(horizontal=8.dp),verticalAlignment=Alignment.CenterVertically){
                Line("재생 대기열  ·  "+queue.paths.size+"곡",Modifier.weight(1f).padding(start=6.dp),ink,17,true)
                if(queue.paths.isNotEmpty()){
                    Chip(if (boostDb == 0) "출력 0 dB" else "출력 +$boostDb dB") {
                boostDb = when (boostDb) {
                    0 -> 3
                    3 -> 6
                    else -> 0
                }
                prefs.edit().putInt("output_boost_db", boostDb).apply()
                NativeEngine.setOutputBoost(boostDb)
            }
            Chip("현재곡"){focusTick++}
                    Chip("비우기"){confirmClear=true}
                }
            }
            val list=queue.paths
            if(list.isEmpty())Box(Modifier.weight(1f).fillMaxWidth().padding(18.dp),contentAlignment=Alignment.Center){
                Column(horizontalAlignment=Alignment.CenterHorizontally){
                    Text("대기열이 비어 있습니다",color=ink,fontWeight=FontWeight.SemiBold)
                    Text("폴더에서 + 를 눌러 추가하거나 곡을 선택해 재생하세요.",color=dim,fontSize=13.sp,textAlign=TextAlign.Center)
                    TextButton(onClick={queueMode=false}){Text("음악 찾아보기")}
                }
            }else BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()){
                val statusIndex=(t.number.substringBefore('/').toIntOrNull()?:0)-1
                val current=if(list.getOrNull(statusIndex)==path)statusIndex else list.indexOf(path)
                val bottomInset = if (current >= 0) (maxHeight - 52.dp).coerceAtLeast(0.dp) else 0.dp
                // Leave room to align the last track with the top of the viewport.
                LaunchedEffect(current,path,maxHeight,focusTick){
                    if(current>=0)queueList.scrollToItem(current)
                }
                LazyColumn(Modifier.fillMaxSize(),state=queueList,contentPadding=PaddingValues(bottom=bottomInset)){
                    itemsIndexed(list){index,item->
                        val e=Entry(File(item).name,item,false)
                        FileRow(e,index==current,false){command("queue_play",item,index,showQueue=true)}
                    }
                }
            }
        }
    }
    @Composable fun Browser(mod:Modifier){
        Column(mod.clip(rounded).background(panel)){
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                horizontalArrangement=Arrangement.spacedBy(4.dp)){
                Segment("폴더",!queueMode,{queueMode=false},Modifier.weight(1f))
                Segment("재생목록",queueMode,{queueMode=true;focusTick++},Modifier.weight(1f))
            }
            HorizontalDivider(color = raised)
            if(queueMode)QueueBrowser(Modifier.weight(1f).fillMaxWidth())
            else FolderBrowser(Modifier.weight(1f).fillMaxWidth())
        }
    }
    if(confirmClear)AlertDialog(onDismissRequest={confirmClear=false},
        title={Text("대기열 비우기")},
        text={Text("현재 재생 중인 곡은 유지하고 나머지 대기열을 비웁니다. 자동 폴더 검색도 중단합니다.")},
        confirmButton={TextButton(onClick={confirmClear=false;command("clear_queue")}){Text("비우기")}},
        dismissButton={TextButton(onClick={confirmClear=false}){Text("취소")}})
    Column(Modifier.fillMaxSize().background(bg).safeDrawingPadding().padding(horizontal=12.dp)){
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            Line(if (full) "재생 중" else "TINEAR", Modifier.weight(1f).padding(start = 4.dp), ink, 21, true)
            Chip(if (full) "목록" else "현재곡") {
                if (full) full = false else { queueMode = true; focusTick++ }
            }
            Box {
                Chip("메뉴") { showOptions = true }
                DropdownMenu(expanded = showOptions, onDismissRequest = { showOptions = false }) {
                    DropdownMenuItem(text = { Text("저장소") }, onClick = {
                        showOptions = false
                        navigate("")
                    })
                    DropdownMenuItem(text = { Text("재생 화면") }, onClick = {
                        showOptions = false
                        full = true
                    })
                    DropdownMenuItem(text = { Text(if (boostDb == 0) "출력 0 dB" else "출력 +$boostDb dB") },
                        onClick = {
                            boostDb = when (boostDb) {
                                0 -> 3
                                3 -> 6
                                else -> 0
                            }
                            prefs.edit().putInt("output_boost_db", boostDb).apply()
                            NativeEngine.setOutputBoost(boostDb)
                        })
                    DropdownMenuItem(text = { Text("위젯 추가") }, onClick = {
                        showOptions = false
                        CarFlacWidget.pin(ctx)
                    })
                }
            }
        }
        if(t.state=="READ_ERROR")Line("음원 읽기 실패 · 저장소 확인 후 재생을 누르세요",color=Color(0xffffca84),n=14)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(bottom=12.dp)){
            if(full && maxWidth>maxHeight && maxWidth>=540.dp)Row(Modifier.fillMaxSize(),
                horizontalArrangement=Arrangement.spacedBy(14.dp),verticalAlignment=Alignment.CenterVertically){
                Box(Modifier.weight(.46f).fillMaxHeight().clickable{full=false},contentAlignment=Alignment.Center){
                    Cover(tags,Modifier.aspectRatio(1f))
                }
                Player(t,tags,Modifier.weight(.54f).fillMaxHeight(),false,{full=false},::act,true)
            }else if(full)Player(t,tags,Modifier.fillMaxSize(),false,{full=false},::act)
            else if(maxWidth>=600.dp && maxWidth>maxHeight)Row(Modifier.fillMaxSize(),horizontalArrangement=Arrangement.spacedBy(12.dp)){
                Browser(Modifier.weight(.58f).fillMaxHeight())
                Player(t,tags,Modifier.weight(.42f).fillMaxHeight(),false,{full=true},::act)
            }else Column(Modifier.fillMaxSize(),verticalArrangement=Arrangement.spacedBy(10.dp)){
                Browser(Modifier.weight(1f).fillMaxWidth())
                PlaybackDock(t, tags, { full = true }, { act { PlaybackService.control("toggle") } },
                    { act { PlaybackService.control("next") } })
            }
        }
    }
}
