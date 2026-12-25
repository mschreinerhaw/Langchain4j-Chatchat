// Only the visual projection is sorted. Table order and evidence positions remain immutable.
function financialChartView(model){
  if(model.intent!=='ranking'||!['bar','horizontal_bar'].includes(model.kind)||!model.values?.[0])return model;
  const first=model.values[0];
  const order=first.map((_,i)=>i).sort((i,j)=>(first[j]??-Infinity)-(first[i]??-Infinity)||i-j);
  const byRank=row=>order.map(i=>row[i]);
  return {...model,kind:'horizontal_bar',categories:byRank(model.categories),values:model.values.map(byRank)};
}

function financialNumber(o={}){
  const percent=o.format==='fraction'||o.format==='percent';
  const unit=percent?'%':o.unit||'';
  const normal=new Intl.NumberFormat('zh-CN',{maximumFractionDigits:2,minimumFractionDigits:percent?2:0});
  const small=new Intl.NumberFormat('zh-CN',{maximumSignificantDigits:4});
  return function fmt(v){
    if(Array.isArray(v))return v.map(fmt).join(' / ');
    if(v==null||v==='')return '—';
    const n=Number(v)*(o.format==='fraction'?100:1);
    if(!Number.isFinite(n))return String(v);
    return (n!==0 && Math.abs(n)<0.01?small:normal).format(n||0)+unit;
  };
}

function financialRole(name){
  const n=String(name).replace(/[（(][^()（）]*[）)]$/u,'').replace(/[ _-]/g,'').toLowerCase();
  if(/^(?:历史|基准|参考|上期|去年同期|上年同期|benchmark|history|reference|previous)/.test(n))return 'history';
  if(/^(?:成交额|成交金额|交易金额|总成交额|金额|amount|turnover|tradeamount|volumeamount|amountsum|totalamount|dayamount)$/.test(n))return 'primary';
  if(/^(?:手续费|总手续费|手续费收入|佣金|佣金收入|fees?|commission|tradingfee|feesum|totalfee|dayfee)$/.test(n))return 'secondary';
  if(/^(?:(?:当日|累计|已实现|未实现|浮动|持仓|净)?(?:盈亏|损益|利润|涨跌幅?|涨跌额)|(?:同比|环比)?增长(?:额|率)?|pnl|profitloss|pricechange|growthrate)$/.test(n))return 'direction';
}

// Directional number labels do not change the palette of marks or axes.
function financialLabelDirection(name,assigned,semantic){
  const role=assigned||financialRole(name);
  if(['history','benchmark','auxiliary'].includes(role))return false;
  if(semantic||role)return ['profitLoss','priceChange','growth','direction'].includes(semantic||role);
  return /^(?:(?:最大|最小|总|同比|环比)?(?:差异[值额]?|差额|增减额?|增减幅度|变动额|变化率|盈亏|利润)|delta|diff|difference)$/i.test(
    String(name).replace(/[（(][^()（）]*[）)]$/u,''));
}

// Split only independent magnitudes. Stacks, history and benchmarks must share a scale.
function financialAxes(option,kind,roles,axis){
  const series=option.series;
  if(!['bar','horizontal_bar','line','area','mixed','combo'].includes(kind)||series.length<2 ||
      series.some(s=>['history','benchmark'].includes(roles.get(s.name))))return;
  const peaks=series.map(s=>s.data.reduce((m,v)=>Math.max(m,Math.abs(v??0)),0));
  const sorted=peaks.filter(v=>v>0).sort((a,b)=>a-b);
  let cut=0,gap=20;
  for(let i=1;i<sorted.length;i++)if(sorted[i]/sorted[i-1]>=gap){
    gap=sorted[i]/sorted[i-1];cut=sorted[i];
  }
  if(!cut)return;
  const horizontal=kind==='horizontal_bar',key=horizontal?'xAxis':'yAxis';
  const base=option[key],secondary=horizontal?'top':'right',sides=horizontal?['下轴','上轴']:['左轴','右轴'];
  option[key]=[base,{...base,position:secondary,splitLine:{show:false},axisLabel:{...base.axisLabel,color:axis}}];
  const sidesByName=new Map();
  series.forEach((s,i)=>{
    const index=peaks[i]>0 && peaks[i]<cut?1:0;
    s[key+'Index']=index;sidesByName.set(s.name,sides[index]);
  });
  option.legend.formatter=name=>name+' · '+sidesByName.get(name);
}

// Resolve exact financial measure names and explicit roles across this report.
function createFinancialTheme(models) {
  const blue='#2478E9',purple='#8B5CE7',reference='#8999AC',neutral='#94A3B8',auxiliary='#DCE3EB';
  const palette=[blue,purple,'#5289BD',reference,neutral,'#AEC6DD'];
  const positive='#C62828',negative='#16834B',ink='#182D44',label='#263550',axis='#738098';
  const roles=new Map(),colors=new Map(),slices=new Map();
  const own=(map,name)=>map && Object.hasOwn(map,name)?map[name]:undefined;
  const blend=(a,b,t)=>'#'+[1,3,5].map(i=>Math.round(parseInt(a.slice(i,i+2),16)*(1-t)+parseInt(b.slice(i,i+2),16)*t).toString(16).padStart(2,'0')).join('');
  const pick=i=>i<palette.length?palette[i]:blend(palette[i%4],i%8<4?'#ffffff':'#183651',0.25);
  const sign=v=>v>0?positive:v<0?negative:neutral;
  const signed=r=>r==='profitLoss'||r==='priceChange'||r==='growth'||r==='direction';
  for(const {names,options:o={}} of models){
    for(const name of names){
      const role=own(o.roles,name)||financialRole(name);
      if(role)roles.set(name,role);
      const color=own(o.colors,name);
      if(color)colors.set(name,color);
    }
  }
  for(const [name,role] of roles){
    if(colors.has(name))continue;
    if(role==='primary')colors.set(name,blue);
    if(role==='secondary')colors.set(name,purple);
    if(role==='benchmark'||role==='history')colors.set(name,reference);
    if(role==='auxiliary')colors.set(name,neutral);
  }
  // Resolve comparison groups before single-series views, independent of page order.
  for(const {names} of [...models].sort((a,b)=>b.names.length-a.names.length)){
    const used=new Set(names.map(n=>colors.get(n)).filter(Boolean));
    for(const name of names){
      if(colors.has(name))continue;
      const role=roles.get(name);
      const color=role==='benchmark'||role==='history'?reference:role==='auxiliary'?auxiliary:
        palette.find(c=>!used.has(c))||pick(used.size);
      colors.set(name,color);used.add(color);
    }
  }
  return function apply(option,{kind,options:o={},categories:x,names}){
    const series=option.series,format=financialNumber(o);
    option.tooltip={...option.tooltip,confine:true,renderMode:'richText',valueFormatter:format,shadowBlur:0,shadowOffsetY:0};
    if(option.title)option.title.textStyle={...option.title.textStyle,color:ink};
    if(option.xAxis && option.yAxis && !option.grid)option.grid={containLabel:true,left:14,right:24,top:48,bottom:18};
    option.color=palette.slice();
    option.backgroundColor='#FFFFFF';
    option.textStyle={...option.textStyle,fontFamily:'Segoe UI, Microsoft YaHei, sans-serif',color:ink};
    option.legend={...option.legend,top:12,itemWidth:16,itemHeight:9,itemGap:18,textStyle:{color:ink}};
    const line={color:auxiliary,width:1,type:'dashed'};
    for(const a of [option.xAxis,option.yAxis].flat().filter(Boolean)){
      a.axisLine={show:true,lineStyle:{color:auxiliary}};
      a.axisLabel={...a.axisLabel,color:axis,hideOverlap:true};
      if(a.type==='value' && (kind!=='scatter'||a===option.yAxis))a.axisLabel.formatter=format;
      a.axisTick={show:false};
      a.splitLine={show:a.type==='value',lineStyle:line};
      if(kind==='line'&&a.type==='value')a.scale=true;
    }
    financialAxes(option,kind,roles,axis);
    if(Array.isArray(option.xAxis))option.grid.top=72;
    if(option.xAxis?.type==='category' && !['bar','line'].includes(kind)){
      const width=Math.max(...x.map(k=>Array.from(String(k)).length*13+4));
      Object.assign(option.xAxis.axisLabel,{width:Math.min(120,width),overflow:'breakAll'});
    }
    if(kind==='heatmap'){
      const min=option.visualMap.min,max=option.visualMap.max,bound=Math.max(Math.abs(min),Math.abs(max))||1;
      option.visualMap=(signed(o.semantic)||(!o.semantic&&names.every(n=>signed(roles.get(n)))))?
        {show:false,min:-bound,max:bound,dimension:2,inRange:{color:[negative,neutral,positive]}}:
        {show:false,min:min===max?min-1:min,max,dimension:2,inRange:{color:['#EFF5FA',blue]}};
    }
    if(option.radar)Object.assign(option.radar,{axisName:{color:axis},splitLine:{lineStyle:line}});
    series.forEach((s,i)=>{
      const assigned=roles.get(s.name);
      const role=['history','benchmark','auxiliary'].includes(assigned)?assigned:o.semantic||assigned;
      const base=colors.get(s.name)||blue;
      const directional=signed(role) && !own(o.colors,s.name);
      s.label={...s.label,color:label};
      s.labelLayout={hideOverlap:true};
      if(['line','bar','scatter','heatmap'].includes(s.type)){
        if(financialLabelDirection(s.name,assigned,o.semantic)){
          s.label.rich={gain:{color:'#DC5555'},loss:{color:'#26966F'},flat:{color:'#8491A4'}};
          s.label.formatter=p=>{
            const n=Array.isArray(p.value)?p.value[s.type==='heatmap'?2:1]:p.value;
            if(!Number.isFinite(n))return format(n);
            return '{'+(n>0?'gain':n<0?'loss':'flat')+'|'+(n>0?'+':'')+format(n)+'}';
          };
        }else if(['line','bar'].includes(s.type))s.label.formatter=p=>format(p.value);
      }
      if(s.type==='bar'||s.type==='scatter'){
        s.itemStyle={color:directional?p=>sign(Array.isArray(p.value)?p.value[1]:p.value):base};
        if(s.type==='bar'){
          s.barMaxWidth=38;s.itemStyle.borderRadius=0;
          if(kind==='horizontal_bar' && o.labels!==false){
            Object.assign(s.label,{show:true,position:'right',distance:5,fontWeight:600});
            option.grid.right=Math.max(option.grid.right||0,76,...s.data.map(v=>format(v).length*8+20));
          }
        }
      }
      if(s.type==='line'){
        const benchmark=role==='benchmark'||role==='history';
        s.lineStyle={width:2,type:benchmark?'dashed':'solid'};
        s.symbol=benchmark?'diamond':'circle';
        s.symbolSize=7;s.showSymbol=x.length<=24;
        if(directional){
          // Finite endpoints are necessary for ECharts to order the line
          // gradient correctly across zero, independent of marker colors.
          const bound=s.data.reduce((m,v)=>Math.max(m,Math.abs(v??0)),0)||1;
          (option.visualMap??=[]).push({show:false,seriesIndex:i,dimension:1,type:'piecewise',
            pieces:[{gte:-bound,lt:0,color:negative},{value:0,color:neutral},{gt:0,lte:bound,color:positive}]});
        }else{
          s.itemStyle={color:base};s.lineStyle.color=base;
        }
        if(kind==='area'&&!benchmark&&!directional)s.areaStyle={opacity:0.1,color:base};
        else delete s.areaStyle;
      }
      if(s.type==='pie'||s.type==='treemap'){
        s.color=x.map(k=>{if(!slices.has(k))slices.set(k,pick(slices.size));return slices.get(k)});
        if(s.type==='pie'){
          Object.assign(s,{itemStyle:{borderWidth:2,borderColor:'#fff'},avoidLabelOverlap:true,
            label:{show:o.labels!==false,formatter:p=>financialNumber({format:'percent'})(p.percent),color:label},radius:kind==='donut'?['39%','61%']:'61%'});
        }
      }
      if(s.type==='funnel'){
        s.color=x.map((_,j)=>blend(blue,'#C2D6E6',j/Math.max(1,x.length-1)));
        s.label={show:o.labels!==false,position:'right',color:ink,formatter:'{b}'};
      }
      if(s.type==='candlestick'){
        // OHLC explicitly identifies price movement.
        s.itemStyle={color:positive,color0:negative,borderColor:positive,borderColor0:negative,borderColorDoji:neutral};
      }
      if(s.type==='gauge'){
        s.axisLine={lineStyle:{color:[[1,auxiliary]]}};s.pointer={itemStyle:{color:base}};
        s.axisLabel.color=axis;s.detail.color=label;
      }
      if(s.type==='radar')s.color=names.map(n=>colors.get(n));
      if(kind==='waterfall'){
        const render=s.renderItem;
        s.renderItem=(params,api)=>{
          const rect=render(params,api);
          rect.style.fill=directional?sign(api.value(2)-api.value(1)):base;
          rect.shape.r=0;return rect;
        };
      }
    });
    return option;
  };
}
