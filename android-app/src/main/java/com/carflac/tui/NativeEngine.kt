package com.carflac.tui
object NativeEngine {
init {
System.loadLibrary("car_flac_core")
}
external fun listDirectory(dirPath: String): String
external fun playFileInDir(filePath: String): Boolean
external fun togglePlayPause(): Boolean
external fun seek(path:String,ms:Long):Boolean
external fun pauseOutput(interrupt:Boolean):Boolean
external fun stop()
external fun next(): Boolean
external fun prev(): Boolean
external fun setOutputBoost(decibels: Int)
external fun setDucking(ducked: Boolean)
external fun pollStatus(): String
external fun queueVersion(): Long
external fun queueSnapshot(): String
external fun enqueueFile(path:String,next:Boolean):Boolean
external fun playQueueItem(index:Int,path:String):Boolean
external fun clearQueue()
external fun versionCode(): Int
}
