package com.carflac.tui

import java.io.RandomAccessFile

data class DsfTags(val text:Map<String,String>,val image:ByteArray?)

// Read just the ID3 frames at the metadata pointer, never the audio payload.
fun dsfTags(path:String):DsfTags=RandomAccessFile(path,"r").use { f ->
    val fields=mutableMapOf<String,String>()
    var art:ByteArray?=null
    fun size(sync:Boolean):Int {
        var value=0
        repeat(4){
            val b=f.readUnsignedByte()
            if(sync)require(b<128)
            value=(value shl if(sync)7 else 8) or b
        }
        return value
    }
    f.seek(20)
    val offset=java.lang.Long.reverseBytes(f.readLong())
    require(offset in 92..(f.length()-10))
    f.seek(offset)
    require(f.readUnsignedByte()==73 && f.readUnsignedByte()==68 && f.readUnsignedByte()==51)
    val v=f.readUnsignedByte()
    require(v==3||v==4)
    f.skipBytes(1)
    val flags=f.readUnsignedByte()
    val end=minOf(f.length(),offset+10+size(true))
    if(flags and 64!=0){
        val skip=size(v==4)
        require(skip>=4)
        f.seek(f.filePointer+skip-(if(v==4)4 else 0))
    }
    var count=0
    while(f.filePointer+10<=end && count++<512){
        val id=String(ByteArray(4).also{f.readFully(it)},Charsets.US_ASCII)
        val n=size(v==4)
        f.skipBytes(2)
        if(n<=0||n>end-f.filePointer)break
        val pic=id=="APIC" && art==null && n<=12*1024*1024
        if(!pic && (id !in listOf("TIT2","TPE1","TPE2","TALB") || n>65536)){
            f.seek(f.filePointer+n);continue
        }
        val data=ByteArray(n).also{f.readFully(it)}
        val encoding=data[0].toInt()
        if(pic){
            val mimeEnd=(1 until n).firstOrNull {data[it].toInt()==0} ?: continue
            if(mimeEnd<1)continue
            var i=mimeEnd+2
            val stride=if(encoding==1||encoding==2)2 else 1
            while(i+stride<=n){
                val zero=data[i].toInt()==0 && (stride==1 || data[i+1].toInt()==0)
                i+=stride
                if(zero){if(i<n)art=data.copyOfRange(i,n);break}
            }
        }else{
            val charset=when(encoding){0->Charsets.ISO_8859_1;1->Charsets.UTF_16;2->Charsets.UTF_16BE;else->Charsets.UTF_8}
            fields[id]=String(data,1,n-1,charset).substringBefore(0.toChar()).trim()
        }
    }
    DsfTags(fields,art)
}
