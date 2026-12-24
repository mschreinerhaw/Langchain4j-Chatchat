// Report-local registry. Only explicit roles carry business semantics.
function createFinancialTheme(models) {
  const palette=['#245A81','#39858A','#6486A6','#B58B4A','#94A3B8','#CBD5E1'];
  const [blue,,,,reference,auxiliary]=palette;
  const positive='#C94A4A',negative='#26866A',label='#334155',axis='#64748B';
  const roles=new Map(),colors=new Map(),slices=new Map();
  const own=(map,name)=>map && Object.hasOwn(map,name)?map[name]:undefined;
  const blend=(a,b,t)=>'#'+[1,3,5].map(i=>Math.round(parseInt(a.slice(i,i+2),16)*(1-t)+parseInt(b.slice(i,i+2),16)*t).toString(16).padStart(2,'0')).join('');
  const translucent=(hex,alpha)=>'rgba('+[1,3,5].map(i=>parseInt(hex.slice(i,i+2),16)).join(',')+','+alpha+')';
  const pick=i=>i<palette.length?palette[i]:blend(palette[i%4],i%8<4?'#ffffff':'#183651',0.25);
  const sign=v=>v>0?positive:v<0?negative:reference;
  const signed=r=>r==='profitLoss'||r==='priceChange';
  for(const {names,options:o={}} of models){
    for(const name of names){
      const role=own(o.roles,name);
      if(role)roles.set(name,role);
      const color=own(o.colors,name);
      if(color)colors.set(name,color);
    }
  }
  // Resolve comparison groups before single-series views, independent of page order.
  for(const {names} of [...models].sort((a,b)=>b.names.length-a.names.length)){
    const used=new Set(names.map(n=>colors.get(n)));
    for(const name of names){
      if(colors.has(name))continue;
      const role=roles.get(name);
      const color=role==='benchmark'||role==='history'?reference:role==='auxiliary'?auxiliary:
        palette.find(c=>!used.has(c))||pick(used.size-1);
      colors.set(name,color);used.add(color);
    }
  }
  return function apply(option,{kind,options:o={},categories:x,names}){
    const series=option.series;
    option.color=palette.slice();
    option.backgroundColor='#FFFFFF';
    option.textStyle={...option.textStyle,fontFamily:'Segoe UI, Microsoft YaHei, sans-serif',color:label};
    option.legend={...option.legend,top:12,itemWidth:16,itemHeight:9,itemGap:18,textStyle:{color:label}};
    const line={color:'#E2E8F0',width:1,type:'dashed'};
    for(const a of [option.xAxis,option.yAxis].flat().filter(Boolean)){
      a.axisLine={show:true,lineStyle:{color:auxiliary}};
      a.axisLabel={...a.axisLabel,color:axis};
      a.axisTick={show:false};
      a.splitLine={show:a.type==='value',lineStyle:line};
      if(kind==='line'&&a.type==='value')a.scale=true;
    }
    if(kind==='heatmap'){
      const min=option.visualMap.min,max=option.visualMap.max,bound=Math.max(Math.abs(min),Math.abs(max))||1;
      option.visualMap=signed(o.semantic)?
        {show:false,min:-bound,max:bound,dimension:2,inRange:{color:[negative,'#FFFFFF',positive]}}:
        {show:false,min:min===max?min-1:min,max,dimension:2,inRange:{color:['#EFF5FA',blue]}};
    }
    if(option.radar)Object.assign(option.radar,{axisName:{color:axis},splitLine:{lineStyle:line}});
    series.forEach((s,i)=>{
      const role=roles.get(s.name)||o.semantic;
      const base=colors.get(s.name)||blue;
      const directional=signed(role);
      s.label={...s.label,color:label};
      if(s.type==='bar'||s.type==='scatter'){
        s.itemStyle={color:directional?p=>sign(Array.isArray(p.value)?p.value[1]:p.value):base};
        if(s.type==='bar'){s.barMaxWidth=38;s.itemStyle.borderRadius=2}
      }
      if(s.type==='line'){
        const benchmark=role==='benchmark';
        s.lineStyle={width:2,type:benchmark?'dashed':'solid'};
        s.symbol=benchmark?'diamond':'circle';
        s.symbolSize=7;s.showSymbol=x.length<=24;
        if(directional){
          // Finite endpoints are necessary for ECharts to order the line
          // gradient correctly across zero, independent of marker colors.
          const bound=s.data.reduce((m,v)=>Math.max(m,Math.abs(v??0)),0)||1;
          (option.visualMap??=[]).push({show:false,seriesIndex:i,dimension:1,type:'piecewise',
            pieces:[{gte:-bound,lt:0,color:negative},{value:0,color:reference},{gt:0,lte:bound,color:positive}]});
        }else{
          s.itemStyle={color:base};s.lineStyle.color=base;
        }
        if(kind==='area'&&!benchmark)s.areaStyle={opacity:1,color:{
          type:'linear',x:0,y:0,x2:0,y2:1,colorStops:[{offset:0,color:translucent(base,0.15)},{offset:1,color:translucent(base,0.08)}]}};
        else delete s.areaStyle;
      }
      if(s.type==='pie'||s.type==='treemap'){
        s.color=x.map(k=>{if(!slices.has(k))slices.set(k,pick(slices.size));return slices.get(k)});
        if(s.type==='pie'){
          Object.assign(s,{itemStyle:{borderWidth:2,borderColor:'#fff'},avoidLabelOverlap:true,
            label:{show:o.labels!==false,formatter:'{d}%',color:label},radius:kind==='donut'?['39%','61%']:'61%'});
        }
      }
      if(s.type==='funnel'){
        s.color=x.map((_,j)=>blend(blue,'#C2D6E6',j/Math.max(1,x.length-1)));
        s.label={show:o.labels!==false,position:'right',color:label,formatter:'{b}'};
      }
      if(s.type==='candlestick'){
        // OHLC explicitly identifies price movement.
        s.itemStyle={color:positive,color0:negative,borderColor:positive,borderColor0:negative,borderColorDoji:reference};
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
          rect.shape.r=2;return rect;
        };
      }
    });
    return option;
  };
}
