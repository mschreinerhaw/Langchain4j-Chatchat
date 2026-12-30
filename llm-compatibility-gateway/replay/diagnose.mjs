// Offline structural replay only. Never print tool names, content, arguments or identifiers.
import {manifest,replayPackage} from '../dist/server/replay-package.js';
import {unpack,limit} from '../dist/server/replay-zip.js';
import {replayField} from '../dist/server/field-replay.js';
import {identify} from '../dist/server/protocol-observation.js';
import {readFileSync,statSync} from 'node:fs';
import {createRequire} from 'node:module';
const explain={
  declaration:'声明无效',choices:'选项过多',prefix:'前缀过长',index:'索引异常',ended:'结束后仍有分片',
  content:'正文类型异常',size:'响应超限',decoder:'解码器拒绝或调用未闭合',reasoning:'推理字段冲突',
  marker:'当前解析器未完整识别标记',empty:'缺少调用',mixed:'标准与原生调用冲突',prose:'正文与调用混排',
  finish:'非法结束原因',parallel:'禁止并行却有多次调用',envelope:'边界或参数不一致',undeclared:'未声明工具',
  selection:'违反工具选择',duplicate:'相同工具与参数重复',unfinished:'缺结束帧',schema:'参数校验失败',protocol:'其他协议错误'
};
try{
  const file=process.argv[2]??'/input.zip';
  const stat=statSync(file);
  if(!stat.isFile()||stat.size>limit+256)throw Error();
  const bytes=readFileSync(file);
  const {records}=manifest.parse(unpack(bytes));
  if(records.length>20)throw Error();
  createRequire(import.meta.url)(process.cwd()+'/native/gateway.node');
  replayPackage(bytes);
  for(const [i,r] of records.entries()){
    const req=r.forwarded??r.inbound;
    console.log('记录',i+1,'状态',r.status,'上游',r.upstreamStatus??'-','工具数',req.tools.length,
      '并行',req.parallel??'默认','选择',req.choice??'默认','线索',r.finding??r.error??'-');
    if(!r.upstream.parts.length)console.log('无可回放上游分片');
    for(const {index,data} of r.upstream.parts){
      const text=data.frames.map(f=>f.text).join('').replace(/^\s*<think>[\s\S]*?<\/think>/,'');
      const kind=identify(text);
      const standard=data.frames.some(f=>f.calls?.length);
      console.log('选项',index,'原配置',data.protocol.tools??'openai','识别',kind??'-','标准调用',standard,
        '分片数',data.frames.length,'结束',data.frames.at(-1)?.end??'-','完整',data.complete&&!r.upstream.limited);
      if(!data.complete||r.upstream.limited||req.limited||req.choice==='specific')
        console.log('记录不完整或约束未完整保留，仅供定位。网关提前拒绝也会导致缺少 DONE。');
      // Legacy masking turns I'll into x12'x13. Do not change the original
      // verdict. Test this hypothesis only on the leading masked prose.
      const pos=text.search(/<tool_call>|<｜DSML｜tool_calls>/);
      if(pos>0 && !standard && data.complete && !r.upstream.limited){
        const prefix=text.slice(0,pos);
        const simulated=prefix.replace(/\bx\d+'x\d+\b/g,'word');
        if(prefix!==simulated){
          const evidence={valid:true,arguments:[]};
          const trial=replayField({...data,protocol:{tools:'field-auto',allowToolText:true},
            frames:[{text:simulated+text.slice(pos),end:data.frames.at(-1)?.end}]},evidence);
          console.log('  假设脱敏词间撇号是英文缩写（合并分片，仅供排查）',trial.startsWith('calls/')?'恢复调用 '+evidence.arguments.length:trial);
        }
      }
      for(const tools of new Set([data.protocol.tools??'openai','qwen','qwen-json','deepseek-v4','deepseek-v4-json','field-auto','field-auto+intro'])){
        const evidence={valid:true,arguments:[]};
        const result=replayField({...data,protocol:{...data.protocol,...(tools==='field-auto+intro'?{tools:'field-auto',allowToolText:true}:{tools})}},evidence);
        console.log(' ',tools,result.startsWith('calls/')?'恢复调用 '+evidence.arguments.length:result,
          evidence.rejection?explain[evidence.rejection]??'拒绝':'');
      }
    }
  }
}catch{
  console.error('无法验证。请使用网关导出的 ZIP，最多勾选 20 条，确认原生组件可用。');
  process.exitCode=1;
}
