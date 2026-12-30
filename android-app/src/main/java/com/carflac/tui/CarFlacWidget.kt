package com.carflac.tui

import android.app.PendingIntent
import android.appwidget.*
import android.content.*
import android.graphics.Bitmap
import android.os.*
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import kotlinx.coroutines.*
import java.io.File

class CarFlacWidget : AppWidgetProvider() {
    override fun onUpdate(ctx:Context,mgr:AppWidgetManager,ids:IntArray)=refreshAll(ctx)
    override fun onAppWidgetOptionsChanged(ctx:Context,mgr:AppWidgetManager,id:Int,opts:Bundle)=refreshAll(ctx)
    override fun onDisabled(ctx:Context){clear()}
    override fun onReceive(ctx:Context,intent:Intent){
        super.onReceive(ctx,intent)
        val action=intent.action
        if(action !in listOf(PREV,PLAY,NEXT,STOP,SEEK))return
        val pending=goAsync()
        scope.launch {
            try{
                if(action!=STOP && action!=SEEK)ctx.startForegroundService(Intent(ctx,PlaybackService::class.java))
                withContext(Dispatchers.IO){
                    when(action){
                        PREV->{ diagnostic("widget_prev"); PlaybackService.control("prev") }
                        PLAY->{ diagnostic("widget_togglePlayPause"); PlaybackService.control("toggle") }
                        NEXT->{ diagnostic("widget_next"); PlaybackService.control("next") }
                        STOP->{ diagnostic("widget_stop"); PlaybackService.control("stop") }
                        SEEK->{
                            val track=intent.getStringExtra("track")
                            val slot=intent.getIntExtra("slot",-1)
                            val status=NativeEngine.pollStatus().split('|',limit=8)
                            val duration=status.getOrNull(5)?.toLongOrNull()?:0L
                            val elapsed=status.getOrNull(4)?.toLongOrNull()?:0L
                            if(!track.isNullOrBlank() && track==status.getOrNull(7) &&
                               duration>0 && slot in 0..42 && status[0] in listOf("PLAY","PAUSE")){
                                val target=when(slot){
                                    41->elapsed-10000L
                                    42->elapsed+10000L
                                    40->duration-1000L
                                    else->duration*slot/40
                                }.coerceIn(0L,(duration-1).coerceAtLeast(0L))
                                diagnostic("widget_seek ms=$target")
                                NativeEngine.seek(track,target)
                            }
                        }
                        else->Unit
                    }
                }
                refreshAll(ctx)
            } finally {pending.finish()}
        }
    }

    companion object {
        private const val SEEK="com.carflac.tui.W_SEEK"
        private val seekViews=intArrayOf(
            R.id.w_seek_0,R.id.w_seek_1,R.id.w_seek_2,R.id.w_seek_3,R.id.w_seek_4,
            R.id.w_seek_5,R.id.w_seek_6,R.id.w_seek_7,R.id.w_seek_8,R.id.w_seek_9,
            R.id.w_seek_10,R.id.w_seek_11,R.id.w_seek_12,R.id.w_seek_13,R.id.w_seek_14,
            R.id.w_seek_15,R.id.w_seek_16,R.id.w_seek_17,R.id.w_seek_18,R.id.w_seek_19,
            R.id.w_seek_20,R.id.w_seek_21,R.id.w_seek_22,R.id.w_seek_23,R.id.w_seek_24,
            R.id.w_seek_25,R.id.w_seek_26,R.id.w_seek_27,R.id.w_seek_28,R.id.w_seek_29,
            R.id.w_seek_30,R.id.w_seek_31,R.id.w_seek_32,R.id.w_seek_33,R.id.w_seek_34,
            R.id.w_seek_35,R.id.w_seek_36,R.id.w_seek_37,R.id.w_seek_38,R.id.w_seek_39,
            R.id.w_seek_40,
            R.id.w_elapsed,R.id.w_remain
        )
        private const val PREV="com.carflac.tui.W_PREV"
        private const val PLAY="com.carflac.tui.W_PLAY"
        private const val NEXT="com.carflac.tui.W_NEXT"
        private const val STOP="com.carflac.tui.W_STOP"
        private const val FLAGS=PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        private var ticker:Job?=null
        private var cover:Job?=null
        private var lastPath=""
        private var tags=Tags()
        private fun clear(){
            ticker?.cancel();cover?.cancel();tags=Tags();lastPath=""
        }
        fun pin(ctx:Context){
            val mgr=AppWidgetManager.getInstance(ctx)
            val requested=runCatching{mgr.isRequestPinAppWidgetSupported &&
                mgr.requestPinAppWidget(ComponentName(ctx,CarFlacWidget::class.java),null,null)}.getOrDefault(false)
            if(!requested) Toast.makeText(ctx,"홈 화면을 길게 누르고 위젯에서 TINEAR를 선택하세요",Toast.LENGTH_LONG).show()
        }
        fun schedule(ctx:Context){
            val app=ctx.applicationContext
            scope.launch{delay(150);refreshAll(app)}
        }
        private fun time(ms:Long)="${ms/60000}:"+((ms/1000)%60).toString().padStart(2,'0')
        private fun views(ctx:Context,c:List<String>,height:Int,partial:Boolean):RemoteViews{
            val rv=RemoteViews(ctx.packageName,R.layout.widget_car_flac)
            val ms=c[4].toLongOrNull()?:0L
            val total=c[5].toLongOrNull()?:0L
            rv.setTextViewText(R.id.w_elapsed,time(ms))
            rv.setTextViewText(R.id.w_remain,time(total))
            rv.setProgressBar(R.id.w_progress,1000,if(total>0)(ms.coerceAtMost(total)*1000/total).toInt() else 0,false)
            if(partial)return rv
            val path=c[7]
            val play=c[0]=="PLAY"
            val open=PendingIntent.getActivity(ctx,5,Intent(ctx,MainActivity::class.java),FLAGS)
            fun button(view:Int,code:Int,action:String){
                val pi=if(path.isEmpty())open else PendingIntent.getBroadcast(ctx,code,
                    Intent(ctx,CarFlacWidget::class.java).setAction(action),FLAGS)
                rv.setOnClickPendingIntent(view,pi)
            }
            val enabled=path.isNotBlank() && total>0 && c[0] in listOf("PLAY","PAUSE")
            seekViews.forEachIndexed { slot,view->
                val request=Intent(ctx,CarFlacWidget::class.java).setAction(SEEK)
                    .putExtra("slot",slot).putExtra("track",path)
                rv.setOnClickPendingIntent(view,if(enabled) PendingIntent.getBroadcast(ctx,100+slot,request,FLAGS) else open)
                rv.setContentDescription(view,if(!enabled)"음악 열기" else when(slot){
                    41->"10초 뒤로"
                    42->"10초 앞으로"
                    40->"마지막 1초로 이동"
                    else->time(total*slot/40)+" 위치로 이동"
                })
            }
            rv.setOnClickPendingIntent(R.id.w_open,open)
            rv.setOnClickPendingIntent(R.id.w_info_box,open)
            button(R.id.w_prev,1,PREV);button(R.id.w_play,2,PLAY)
            button(R.id.w_stop,3,STOP);button(R.id.w_next,4,NEXT)
            rv.setImageViewResource(R.id.w_play,if(play)R.drawable.ic_w_pause else R.drawable.ic_w_play)
            rv.setContentDescription(R.id.w_play,if(play)"일시정지" else "재생")
            val caption=listOf(tags.artist,tags.album).filter{it.isNotBlank()}.joinToString(" · ")
            rv.setTextViewText(R.id.w_title,tags.title.ifBlank{File(path).nameWithoutExtension.ifBlank{ctx.getString(R.string.app_name)}})
            rv.setTextViewText(R.id.w_meta,if(path.isEmpty())"눌러서 음악 선택" else caption.ifBlank{c[6]})
            rv.setTextViewText(R.id.w_pcm,if(path.isEmpty())"LOCAL  /  FLAC" else if(c[2].startsWith("DSD"))c[2] else "FLAC   "+c[2].replace("/"," · ")+"   "+c[3])
            rv.setViewVisibility(R.id.w_time,if(height>=130)View.VISIBLE else View.GONE)
            rv.setViewVisibility(R.id.w_pcm,if(height>=151)View.VISIBLE else View.GONE)
            val art=tags.art
            if(art!=null)rv.setImageViewBitmap(R.id.w_art,art) else rv.setImageViewResource(R.id.w_art,R.drawable.ic_w_note)
            return rv
        }
        fun refreshAll(ctx:Context){
            val app=ctx.applicationContext
            ticker?.cancel()
            val mgr=AppWidgetManager.getInstance(app)
            val ids=mgr.getAppWidgetIds(ComponentName(app,CarFlacWidget::class.java))
            if(ids.isEmpty()){clear();return}
            ticker=scope.launch {
                var lastKey=""
                while(isActive){
                    val c=withContext(Dispatchers.IO){NativeEngine.pollStatus().split('|',limit=8)}
                    val path=c[7]
                    if(path!=lastPath){
                        lastPath=path;tags=Tags();cover?.cancel()
                        if(path.isNotBlank())cover=scope.launch{
                            val result=withContext(Dispatchers.IO){
                                val m=loadTags(path)
                                val b=m.art
                                if(b==null)m else {
                                    val factor=minOf(1f,192f/maxOf(b.width,b.height))
                                    m.copy(art=Bitmap.createScaledBitmap(b,(b.width*factor).toInt().coerceAtLeast(1),
                                        (b.height*factor).toInt().coerceAtLeast(1),true))
                                }
                            }
                            if(lastPath==path){tags=result;refreshAll(app)}
                        }
                    }
                    val key=c[0]+"|"+c[3]+"|"+path
                    val partial=key==lastKey
                    for(id in ids){
                        val h=if(partial)0 else mgr.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT,140)
                        val rv=views(app,c,h,partial)
                        if(partial)mgr.partiallyUpdateAppWidget(id,rv) else mgr.updateAppWidget(id,rv)
                    }
                    if(c[0]!="PLAY")break
                    lastKey=key
                    delay(1000)
                }
            }
        }
    }
}
