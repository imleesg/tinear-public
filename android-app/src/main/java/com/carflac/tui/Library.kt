package com.carflac.tui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File

data class Tags(val title:String="",val artist:String="",val album:String="",val art:Bitmap?=null)

private fun thumbnail(bytes:ByteArray?, file:File?=null):Bitmap? {
    val opts=BitmapFactory.Options().apply { inSampleSize=1 }
    fun decode() = if(bytes!=null) BitmapFactory.decodeByteArray(bytes,0,bytes.size,opts)
                   else BitmapFactory.decodeFile(file?.path,opts)
    opts.inJustDecodeBounds=true
    decode()
    if(opts.outWidth<=0 || opts.outHeight<=0) return null
    opts.inJustDecodeBounds=false
    while(maxOf(opts.outWidth,opts.outHeight)/opts.inSampleSize>768) opts.inSampleSize*=2
    return decode()
}
private fun folderArt(dir:File?):Bitmap? {
    val names=dir?.listFiles()?.associateBy { it.name.lowercase() } ?: return null
    for(base in listOf("cover","folder","front","album","albumart")) {
        for(ext in listOf("jpg","jpeg","png","webp")) {
            val f=names["$base.$ext"] ?: continue
            runCatching {thumbnail(null,f)}.getOrNull()?.let{return it}
        }
    }
    val images=names.values.filter { it.isFile && !it.name.startsWith(".") &&
        it.extension.lowercase() in setOf("jpg","jpeg","png","webp") }
    val candidate=images.firstOrNull { it.nameWithoutExtension.equals(dir.name,true) }
        ?: images.singleOrNull()
    return candidate?.let { thumbnail(null,it) }
}
fun loadTags(path:String):Tags {
    if(path.isEmpty()) return Tags()
    val tags=runCatching {
        if(path.endsWith(".dsf",true)){
            val (fields,image)=dsfTags(path)
            return@runCatching Tags(fields["TIT2"].orEmpty(),fields["TPE1"]?:fields["TPE2"].orEmpty(),
                fields["TALB"].orEmpty(),image?.let {thumbnail(it)})
        }
        val r=MediaMetadataRetriever()
        try {
            r.setDataSource(path)
            fun tag(k:Int)=r.extractMetadata(k)?.trim().orEmpty()
            Tags(tag(MediaMetadataRetriever.METADATA_KEY_TITLE),tag(MediaMetadataRetriever.METADATA_KEY_ARTIST).ifBlank{tag(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)},tag(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                 runCatching { r.embeddedPicture?.let { thumbnail(it) } }.getOrNull())
        } finally {r.release()}
    }.getOrDefault(Tags())
    if(tags.art!=null)return tags
    val embedded=runCatching {
        if(path.endsWith(".flac",true)) flacPicture(path)
        else MediaMetadataRetriever().let { r ->
            try { r.setDataSource(path); r.embeddedPicture?.let{thumbnail(it)} } finally { r.release() }
        }
    }.getOrNull()
    return tags.copy(art=embedded?:runCatching{folderArt(File(path).parentFile)}.getOrNull())
}

// Read bounded FLAC PICTURE blocks when Android metadata extraction fails.
private fun flacPicture(path:String):Bitmap? = java.io.RandomAccessFile(path,"r").use { f ->
    if(f.readInt()!=0x664C6143)return null
    var other:Bitmap?=null
    repeat(256){
        val h=f.readInt()
        val end=f.filePointer+(h and 0xffffff)
        if(end>f.length())return other
        if((h ushr 24 and 127)==6 && end-f.filePointer>=32){
            val type=f.readInt()
            repeat(2){
                val n=f.readInt()
                require(n>=0 && f.filePointer+n<=end)
                f.seek(f.filePointer+n)
            }
            require(f.filePointer+20<=end)
            f.skipBytes(16)
            val len=f.readInt()
            if(len in 1..12582912 && f.filePointer+len<=end && (type==3 || other==null)){
                val img=thumbnail(ByteArray(len).also{f.readFully(it)})
                if(type==3 && img!=null)return img
                if(img!=null)other=img
            }
        }
        if(h<0)return other
        f.seek(end)
    }
    other
}

data class Entry(val name:String,val path:String,val dir:Boolean)
fun browse(ctx:Context,path:String):List<Entry>? = runCatching {
    if(path.isEmpty()){
        val drives=mutableListOf(Entry("음악",Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC).path,true),
            Entry("내부 저장소",Environment.getExternalStorageDirectory().path,true))
        val volumes=ctx.getSystemService(StorageManager::class.java).storageVolumes
        for(v in volumes.filter{!it.isPrimary}){
            val root=if(Build.VERSION.SDK_INT>=30)v.directory else v.uuid?.let{File("/storage",it)}
            if(root!=null && root.isDirectory)drives.add(Entry(v.getDescription(ctx),root.path,true))
        }
        File("/storage").listFiles()?.filter{it.name !in listOf("emulated","self") && it.isDirectory}?.forEach {
            drives.add(Entry("USB · "+it.name,it.path,true))
        }
        drives.distinctBy{it.path}
    } else {
        check(File(path).isDirectory && File(path).canRead())
        val raw=NativeEngine.listDirectory(path)
        if(raw=="!READ_ERROR" || raw.isBlank()){
            // Check via Android too: listFiles returns null on access failure.
            val children=File(path).listFiles() ?: error("READ_ERROR")
            children.filter{!it.name.startsWith(".") && (it.isDirectory || it.extension.lowercase() in setOf("flac","dsf"))}
                .map{Entry(it.name,it.path,it.isDirectory)}
                .sortedWith(compareByDescending<Entry>{it.dir}.thenBy{it.name.lowercase()})
        }else raw.lineSequence().mapNotNull{
            val c=it.split('\t',limit=3)
            if(c.size==3) Entry(c[1],c[2],c[0]=="D") else null
        }.toList()
    }
}.onFailure { diagnostic("folder_error cause=${it.javaClass.simpleName}") }.getOrNull()
