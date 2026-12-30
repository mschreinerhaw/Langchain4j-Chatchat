import {isDeepStrictEqual} from 'node:util';
import {ResponseProtocol} from '../protocol/compat.js';
import type {Protocol} from '../protocol/compat-schema.js';
import type {JsonObject} from '../protocol/rules.js';

// Candidate sees the very same post-rule frames. No writer, retry, persistence
// of content, or effect on active parser error handling.
export class Shadow extends ResponseProtocol {
  private candidate?:ResponseProtocol;
  private different=false;
  private rejected=false;
  private finished=false;

  constructor(protocol:Protocol,payload:JsonObject){
    super(protocol,payload);
    try{this.candidate=new ResponseProtocol({...protocol,tools:'adaptive',allowToolText:true},{tools:payload.tools,tool_choice:payload.tool_choice,parallel_tool_calls:payload.parallel_tool_calls});}
    catch{this.rejected=true;}
  }

  override normalize(frame:JsonObject,stream:boolean,event?:string){
    let trial:JsonObject|undefined;
    try{trial=this.candidate?.normalize(structuredClone(frame),stream,event);}
    catch{this.rejected=true;this.candidate=undefined;}
    const active=super.normalize(frame,stream,event);
    if(trial&&!this.different){
      try{
        const projection=(value:JsonObject)=>(value.choices as JsonObject[]|undefined)?.map((choice:JsonObject)=>{
          const item=choice[stream?'delta':'message'] as JsonObject|undefined;
          return [choice.index,choice.finish_reason,item?.content,item?.reasoning_content,
            (item?.tool_calls as JsonObject[]|undefined)?.map((call:JsonObject)=>[call.index,call.type,call.function])];
        });
        this.different=!isDeepStrictEqual(projection(active),projection(trial));
      }catch{this.rejected=true;this.candidate=undefined;}
    }
    return active;
  }

  override assertFinished(){
    super.assertFinished();
    try{this.candidate?.assertFinished();this.finished=true;}
    catch{this.rejected=true;}
  }

  outcome(completed:boolean){
    if(!completed)return 'incomplete';
    if(this.rejected)return 'rejected';
    if(!this.finished)return 'incomplete';
    return this.different?'different':'same';
  }
}
