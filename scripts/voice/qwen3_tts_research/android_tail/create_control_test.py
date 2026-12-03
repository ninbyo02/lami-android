#!/usr/bin/env python3
from pathlib import Path
import json
import argparse
p=argparse.ArgumentParser(description='Generate controls around the actual runtime frame body and fake ET boundary')
p.add_argument('--repo',type=Path,default=Path(__file__).resolve().parents[4])
p.add_argument('--output',type=Path,required=True)
a=p.parse_args();o=a.output.resolve();o.mkdir(parents=True,exist_ok=True)
runtime=(a.repo/'app/src/main/java/io/github/ninbyo02/lami/tts/LamiQwenAuditionRuntime.kt').read_text()
start=runtime.index('            suspend fun predictFrame() {')
end=runtime.index('            if (schedule == null) predictFrame()',start)
frame=runtime[start:end]
(o/'FakeExecuTorch.kt').write_text(r'''package org.pytorch.executorch
import java.io.File
class Tensor(private val values: FloatArray, private val dims: LongArray) {
 fun shape()=dims.copyOf()
 val dataAsFloatArray get()=values.copyOf()
 companion object { fun fromBlob(values: FloatArray, dims: LongArray)=Tensor(values.copyOf(),dims.copyOf()) }
}
class EValue(private val tensor: Tensor) {
 fun toTensor()=tensor
 companion object { fun from(tensor: Tensor)=EValue(tensor) }
}
data class Call(val file:String,val inputs:List<FloatArray>)
class Module(private val file:String) {
 var closed=false
 fun loadMethod(name:String) { check(name=="forward"); if(file==failLoad)error("injected load") }
 fun forward(vararg inputs:EValue):Array<EValue> {
  check(!closed)
  val v=inputs.map{it.toTensor().dataAsFloatArray};calls+=Call(file,v)
  if(file==failForward)error("injected forward")
  fun out(values:FloatArray,shape:LongArray)=EValue.from(Tensor.fromBlob(values,shape))
  if(file=="student-tail.pte"||file=="model.pte") {
   val result=FloatArray((16-keep)*2048){-100f}
   repeat(16-keep){result[it*2048+17+it]=100f}
   return arrayOf(out(result,longArrayOf(1,(16-keep).toLong(),2048)))
  }
  if(file=="init.pte")return arrayOf(out(FloatArray(256){v[0][0]+v[1][0]+v[2][0]},longArrayOf(1,256)))
  val index=file.removePrefix("step-").removeSuffix(".pte").toInt()
  val logits=FloatArray(2048){-100f};logits[17+index]=100f
  return arrayOf(out(logits,longArrayOf(1,2048)),out(FloatArray(256){v[0][0]+v[1][0]+index},longArrayOf(1,256)))
 }
 fun close(){check(!closed);closed=true;closedFiles+=file}
 companion object {
  const val LOAD_MODE_MMAP=1
  var keep=2
  var failLoad:String?=null
  var failForward:String?=null
  val calls=mutableListOf<Call>()
  val loadedFiles=mutableListOf<String>()
  val closedFiles=mutableListOf<String>()
  fun reset(){calls.clear();loadedFiles.clear();closedFiles.clear();failLoad=null;failForward=null}
  fun load(path:String,mode:Int,threads:Int):Module {check(mode==1&&threads in listOf(1,2,4));val file=File(path).name;loadedFiles+=file;return Module(file)}
 }
}
''')
head=r'''package io.github.ninbyo02.lami.tts
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.pytorch.executorch.Module
private const val CODEBOOK_SIZE=2048
private fun sha(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
private fun logits(code:Int)=FloatArray(2048){-100f}.also{it[code]=100f}
private class FakeHead(val index:Int){ fun logits(hidden:FloatArray,unused:Any?):FloatArray {check(hidden[0]==(101+index).toFloat());return logits(index+7)} }
private class FakeEmbedding(val index:Int){fun row(code:Int)=FloatArray(1024){(index+1)*1000f+code}}
private class FakePredictor {
 val positions=mutableListOf<Int>();val discarded=mutableListOf<Int>()
 suspend fun startFrame(hidden:FloatArray,last:FloatArray,active:suspend()->Unit):FloatArray {active();positions.clear();discarded.clear();positions+=0;positions+=1;return FloatArray(1024){101f}}
 suspend fun step(embedding:FloatArray,position:Int,active:suspend()->Unit):FloatArray {active();check(position==positions.size);positions+=position;return FloatArray(1024){100f+position}}
 suspend fun lastStep(embedding:FloatArray,position:Int,active:suspend()->Unit):FloatArray {discarded+=position;return step(embedding,position,active)}
}
private class Sampling {
 val original=LamiVoiceCodecSampler();var calls=0
 fun choose(logits:FloatArray,allowed:Set<Int>):Int {calls++;return original.choose(logits,allowed)}
}
private suspend fun checkFrame(tailStudent:LamiQwenTailStudent?, keep:Int, kind:String) {
 val hidden=FloatArray(1024){10f};val last=FloatArray(1024){100f};val sum=last.copyOf()
 val row=LongArray(16);row[0]=3
 val predictor=FakePredictor();val predictorHeads=List(15){FakeHead(it)};val predictorEmbeddings=List(15){FakeEmbedding(it)}
 val sampler=Sampling();val codecAllowed=(0 until 2048).toSet();val parallelHeadStage:Any?=null
 val optimizePredictor=true;val onPredictorTiming:Any?=Any();val checkActive:suspend()->Unit={}
 var forwardNanos=0L;var headNanos=0L;var sampleNanos=0L;var embeddingNanos=0L
'''
tail=r'''
 predictFrame()
 check(sampler.calls==15)
 val reference=LamiVoiceCodecSampler()
 repeat(15){reference.choose(logits(1),codecAllowed)}
 check(sampler.original.choose(FloatArray(2048),codecAllowed)==reference.choose(FloatArray(2048),codecAllowed))
 check(predictor.positions==(0 until if(tailStudent==null)16 else keep).toList())
 check(predictor.discarded==when{tailStudent==null->listOf(15);keep==4->listOf(3);else->emptyList<Int>()})
 var expected=100f
 for(book in 1..15) {val code=if(tailStudent==null||book<keep)book+6 else 17+book-keep
  check(row[book]==code.toLong());expected+=book*1000f+code }
 check(sum.all{it==expected})
 if(tailStudent!=null) {
  val records=Module.calls.takeLast(if(kind=="gru")17-keep else 1)
  val init=records.first();check(init.inputs.map{it[0]}==listOf(10f,(100+keep-1).toFloat(),(keep-1)*1000f+row[keep-1]))
  if(kind=="gru") {
   var state=init.inputs.sumOf{it[0].toDouble()}.toFloat()
   for(relative in 0 until 16-keep) {
    val item=records[relative+1];check(item.file=="step-$relative.pte")
    val previousBook=keep+relative-1
    val embedding=previousBook*1000f+row[previousBook]
    check(item.inputs[0].all{it==state});check(item.inputs[1].all{it==embedding})
    state+=embedding+relative
   }
  }
  val d=tailStudent.diagnostics();check(d.getLong("steps")==d.getLong("calls")*(16-keep));check(d.getLong("completed_frames")==d.getLong("calls"))
 }
}
private fun fixture(base:File,id:String,keep:Int,kind:String):File {
 val dir=base.resolve("experimental-tail/$id");check(dir.mkdirs())
 val roles=if(kind=="gru")listOf("init")+(0 until 16-keep).map{"step-$it"} else listOf("student-tail")
 val records=roles.map{role->val file=dir.resolve("$role.pte");file.writeText("fixture:$role");JSONObject().put("name",role).put("file",file.name).put("bytes",file.length()).put("sha256",sha(file.readBytes()))}
 val m=JSONObject().put("schema",1).put("kind",if(kind=="gru")"experimental hybrid conditional TailGRU" else "experimental hybrid tail student").put("keep_original_codebooks",keep)
 if(kind=="gru")m.put("width",256).put("tail_steps",16-keep).put("init_inputs",JSONArray("[[1,1024],[1,1024],[1,1024]]")).put("init_output",JSONArray("[1,256]"))
  .put("step_inputs",JSONArray("[[1,256],[1,1024]]")).put("step_outputs_in_order",JSONArray("[[1,2048],[1,256]]")).put("artifacts",JSONArray(records)).put("total_pte_bytes",records.sumOf{it.getLong("bytes")})
 else m.put("input_shapes",JSONArray("[[1,1024],[1,1024],[1,1024]]")).put("output_shape",JSONArray("[1,${16-keep},2048]")).put("pte_bytes",records.single().getLong("bytes")).put("pte_sha256",records.single().getString("sha256"))
 val file=dir.resolve("manifest.json");file.writeText(m.toString());return file
}
private fun select(file:File) {
 System.setProperty(LamiQwenTailStudent.SELECTOR_PROPERTY,file.parentFile.name)
 System.setProperty(LamiQwenTailStudent.MANIFEST_PROPERTY,sha(file.readBytes()))
 System.setProperty(LamiQwenTailStudent.THREADS_PROPERTY,"4")
}
private suspend fun expectFailure(action:suspend()->Unit) {var failed=false;try{action()}catch(_:Exception){failed=true};check(failed)}
fun main(args:Array<String>)=runBlocking {
 val base=File(args.single()).canonicalFile;check(base.mkdirs());var checks=0
 Module.reset()
 check(LamiQwenTailStudent.openIfRequested(base){}==null);check(Module.loadedFiles.isEmpty());checks++
 checkFrame(null,16,"baseline");checks++
 for(kind in listOf("mlp","gru"))for(keep in listOf(2,4)) {
  Module.reset();Module.keep=keep
  val file=fixture(base,"$kind-$keep",keep,kind);select(file)
  val stage=checkNotNull(LamiQwenTailStudent.openIfRequested(base){})
  checkFrame(stage,keep,kind);checkFrame(stage,keep,kind)
  stage.close();stage.close();check(Module.loadedFiles.size==Module.closedFiles.size);checks+=3
 }
 Module.reset();Module.keep=2;val file=fixture(base,"failure",2,"gru");select(file)
 val stage=checkNotNull(LamiQwenTailStudent.openIfRequested(base){})
 expectFailure {stage.nextLogits(2,FloatArray(1024)){}}
 stage.beginFrame(FloatArray(1024),FloatArray(1024),FloatArray(1024)){}
 expectFailure {stage.nextLogits(3,FloatArray(1024)){}}
 stage.nextLogits(2,FloatArray(1024)){}
 Module.failForward="step-1.pte";expectFailure {stage.nextLogits(3,FloatArray(1024)){}}
 Module.failForward=null;expectFailure {stage.nextLogits(3,FloatArray(1024)){}}
 stage.beginFrame(FloatArray(1024),FloatArray(1024),FloatArray(1024)){}
 stage.nextLogits(2,FloatArray(1024)){};stage.close();checks+=5
 Module.reset();select(file);Module.failLoad="step-3.pte"
 expectFailure{LamiQwenTailStudent.openIfRequested(base){}}
 check(Module.loadedFiles.size==5&&Module.closedFiles.size==5);checks++
 Module.reset();select(file);System.setProperty(LamiQwenTailStudent.THREADS_PROPERTY,"bad")
 expectFailure{LamiQwenTailStudent.openIfRequested(base){}};check(Module.loadedFiles.isEmpty());checks++
 Module.reset();select(file)
 expectFailure{LamiQwenTailStudent.openIfRequested(base){if(Module.loadedFiles.size==3)throw kotlinx.coroutines.CancellationException("cancel load")}}
 check(Module.loadedFiles.size==3&&Module.closedFiles.size==3);checks++
 Module.reset();select(file);val cancellable=checkNotNull(LamiQwenTailStudent.openIfRequested(base){})
 cancellable.beginFrame(FloatArray(1024),FloatArray(1024),FloatArray(1024)){}
 val count=Module.calls.size
 expectFailure{cancellable.nextLogits(2,FloatArray(1024)){throw kotlinx.coroutines.CancellationException("cancel step")}}
 check(Module.calls.size==count)
 cancellable.nextLogits(2,FloatArray(1024)){};cancellable.close();checks++
 Module.reset();select(file);val changed=file.parentFile.resolve("step-0.pte")
 val data=changed.readBytes();data[0]=(data[0].toInt() xor 1).toByte();changed.writeBytes(data)
 expectFailure{LamiQwenTailStudent.openIfRequested(base){}};check(Module.loadedFiles.isEmpty());checks++
 println(JSONObject().put("passed",true).put("checks",checks).put("scope","Actual stage and source-extracted runtime frame control with fake ET boundary; no model/voice-quality or device claim"))
}
'''
(o/'ControlMain.kt').write_text(head+frame+tail)
print(json.dumps({'generated':str(o),'runtime_frame_source_chars':len(frame)}))
