// Independent wire writers from the pinned template families in corpus/sources.json.
// The expected arguments are constructed first and never inferred from parser output.
export const formats=['qwen25','qwen-json','qwen','deepseek-v3','deepseek-v31','deepseek','deepseek-v4','deepseek-v41'];
export function render(format,calls){
  const json=JSON.stringify;
  if(format==='qwen-json'||format==='qwen25')return calls.map(([name,args])=>
    '<tool_call>\n'+json({name,arguments:args})+'\n</tool_call>').join('\n');
  if(format==='qwen')return calls.map(([name,args])=>['<tool_call>','<function='+name+'>',
    ...Object.entries(args).flatMap(([k,v])=>['<parameter='+k+'>',typeof v==='string'?v:json(v),'</parameter>']),
    '</function>','</tool_call>'].join('\n')).join('\n');
  if(['deepseek-v3','deepseek-v31'].includes(format)){
    const old=format==='deepseek-v3';
    return '<｜tool▁calls▁begin｜>'+calls.map(([name,args])=>'<｜tool▁call▁begin｜>'+
      (old?'function<｜tool▁sep｜>'+name+'\n```json\n'+json(args)+'\n```':name+'<｜tool▁sep｜>'+json(args))+
      '<｜tool▁call▁end｜>').join(old?'\n':'')+'<｜tool▁calls▁end｜>';
  }
  const p='｜DSML｜'+(format==='deepseek-v41'?' ':'');
  const outer=p+({deepseek:'function_calls','deepseek-v4':'tool_calls','deepseek-v41':'calls'})[format];
  return ['<'+outer+'>',...calls.flatMap(([name,args])=>['<'+p+'invoke name="'+name+'">',
    ...Object.entries(args).map(([k,v])=>'<'+p+'parameter name="'+k+'" string="'+(typeof v==='string')+'">'+
      (typeof v==='string'?v:json(v))+'</'+p+'parameter>'),'</'+p+'invoke>']),'</'+outer+'>'].join('\n');
}

export function declarations(expected){
  const definitions=new Map();
  for(const [name,args] of expected){
    const properties=Object.fromEntries(Object.entries(args).map(([k,v])=>[k,{type:v===null?'null':
      Array.isArray(v)?'array':Number.isInteger(v)?'integer':typeof v}]));
    definitions.set(name,{type:'function',function:{name,parameters:{
      type:'object',properties,required:Object.keys(properties),additionalProperties:false}}});
  }
  return [...definitions.values()];
}

const assets=['orders','refunds','positions','trades','customers','fees','cashflow','dividends'];
const fields=['amount','quantity','price','balance','exchange_rate','commission','tax','discount'];
export function* business(){
  const unique=new Set();
  for(const [a,asset] of assets.entries())for(const [b,field] of fields.entries()){
    const path='input/'+asset+'/'+field;
    const cases=[
      ['read',{filePath:path+'.xlsx',offset:1+a,limit:20*(b+1)}],
      ['edit',{filePath:asset+'.py',oldString:'total = df["'+field+'"].sum()',newString:'total = (\n    df["'+field+'"]\n    .dropna().sum()\n)'}],
      ['write',{path:path+'.js',content:'// 第 '+(a+1)+' 段\r\nconst '+field+' = "'+asset+'\\\\data";\nconsole.log("🌐", '+field+');\n'}],
      ['python',{code:"import pandas as pd\ndf = pd.read_excel('"+asset+".xlsx')\nif len(df) > 0:\n    print(df['"+field+"'].mean())"}],
      ['analysis_query',{source:{dataset:asset,columns:[field],filters:[{op:'gt',value:b+0.25}]},groupBy:['地区','日期'],limit:50+a,preview:false,missing:null}],
      ['mcp_search',{业务:asset,条件:{字段:field,值:['沪深','A&B','O\'Brien']},includeDetails:b%2===0}],
      ['sql',{query:"SELECT \""+field+"\"\nFROM "+asset+"\nWHERE name = 'O''Brien' AND "+field+" >= 0.01"}],
      ['html',{html:'<section data-table="'+asset+'"><title>'+field+'</title>\n<script>if (x < 3 && y > 0) render("中文")</script></section>'}],
      ['security_lookup',{customer:String(100*a+b).padStart(8,'0'),asset,field,amount:'9007199254740993.01',rate:(b+1)/32,enabled:true}],
    ];
    for(const [j,call] of cases.entries()){
      const format=formats[(a+b+j)%formats.length];
      const expected=[call];
      if((a+b+j)%5===0)expected.push(['manifest',{path:path+'.json'}]);
      const key=JSON.stringify(expected);
      if(unique.has(key))throw Error('repeated semantic input');
      unique.add(key);
      const reasoning=format!=='qwen25' && (b+j)%3===1?'检查 '+asset+' 的 '+field:'';
      const raw=(reasoning?'<think>'+reasoning+'</think>\n\n':'')+render(format,expected);
      yield {id:[asset,field,call[0]].join('/'),format,raw,expected,reasoning,source:'synthetic'};
    }
  }
}
