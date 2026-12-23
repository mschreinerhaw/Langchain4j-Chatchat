(function renderChart({kind,categories:x,names,values,options:o,theme,color,intent},suffix='') {
  // Build only declarative options from validated inputs.
  const el=document.getElementById('chart'+suffix), status=document.getElementById('validation'+suffix);
  const dark=theme==='dashboard-dark', ink=dark?'#e6edf3':'#182433';
  const chart=echarts.init(el,dark?'dark':null);
  const format=n=>n==null?'—':(Array.isArray(n)?n.map(format).join(' / '):
    (o.format==='fraction'?Number((n*100).toPrecision(14)):n).toLocaleString('zh-CN',{maximumSignificantDigits:15})
      +(o.format && o.format!=='number'?'%':o.unit||''));
  const axis={type:'value',axisLabel:{formatter:format}};
  const category={type:'category',data:x,axisLabel:{hideOverlap:true,width:75,overflow:'truncate'}};
  const label={show:!!o.labels,formatter:p=>format(p.value)};
  const option={animation:false,backgroundColor:'transparent',color:[color,'#e88524','#13ae9b','#8464ce','#cf4669','#679824'],
    tooltip:{trigger:'item',confine:true,renderMode:'richText',valueFormatter:format},
    legend:{type:'scroll',top:0,textStyle:{color:ink}},
    grid:{top:55,bottom:35,left:16,right:24,containLabel:true}};
  let series=names.map((name,i)=>({name,data:values[i],label,type:kind}));
  function cartesian(horizontal=false) {
    option.xAxis=horizontal?axis:category;
    option.yAxis=horizontal?{...category,inverse:true}:axis;
    option.tooltip.trigger='axis';
  }
  switch(kind) {
    case 'pie': case 'donut': case 'treemap':
      series[0].data=x.map((name,i)=>({name,value:values[0][i]}));
      if(kind==='treemap'){
        Object.assign(series[0],{roam:false,nodeClick:false,breadcrumb:{show:false},sort:false,
          visibleMin:0,label:{show:true,formatter:p=>p.name+' '+format(p.value)}});
      }else{
        Object.assign(series[0],{type:'pie',radius:kind==='donut'?['35%','62%']:'62%',center:['50%','55%']});
      }
      break;
    case 'radar':
      option.radar={radius:'56%',indicator:x.map(name=>({name,min:o.min,max:o.max}))};
      series=[{type:'radar',data:names.map((name,i)=>({name,value:values[i]})),label}];
      break;
    case 'gauge':
      Object.assign(series[0],{min:o.min,max:o.max,data:[{name:x[0],value:values[0][0]}],
        detail:{formatter:format,fontSize:20},axisLabel:{formatter:format}});
      break;
    case 'heatmap': {
      const z=values.flat();
      option.xAxis=category;
      option.yAxis={type:'category',data:names};
      option.visualMap={min:Math.min(...z),max:Math.max(...z),show:false,inRange:{color:['#dbeafe',color]}};
      series=[{type:'heatmap',data:values.flatMap((row,j)=>row.map((v,i)=>[i,j,v])),
        label:{show:!!o.labels,formatter:p=>format(p.value[2])}}];
      break;
    }
    case 'scatter':
      option.xAxis={type:'value'};
      option.yAxis=axis;
      series.forEach((s,j)=>s.data=x.map((a,i)=>[a,values[j][i]]));
      break;
    case 'waterfall':
      cartesian();
      Object.assign(series[0],{type:'custom',encode:{x:0,y:[1,2]},data:values[0].map(([a,b],i)=>[i,a,b]),
        renderItem(_,api){
          const [cx,y]=api.coord([api.value(0),api.value(1)]);
          const end=api.coord([api.value(0),api.value(2)])[1], w=api.size([1,0])[0]*0.6;
          return {type:'rect',shape:{x:cx-w/2,y:Math.min(y,end),width:w,height:Math.abs(end-y)},
            style:{fill:end<y?color:'#e88524'}};
        }});
      break;
    default:
      cartesian(kind==='horizontal_bar');
      series.forEach((s,i)=>{
        if(kind==='area') Object.assign(s,{type:'line',areaStyle:{opacity:0.18}});
        if(kind==='horizontal_bar') s.type='bar';
        if(kind==='stacked_bar') Object.assign(s,{type:'bar',stack:'total'});
        if(kind==='mixed') s.type=i?'line':'bar';
      });
  }
  if(theme==='financial-light'){
    const palette=['#245A81','#168A91','#695AA6','#9B6A27','#507497','#4D7973','#98637F','#617384'];
    option.color=palette;
    option.textStyle={fontFamily:'Segoe UI, Microsoft YaHei, sans-serif',color:'#243746'};
    option.legend={...option.legend,top:12,itemWidth:16,itemHeight:9,itemGap:18};
    // Keep zero baselines for magnitude encodings, allow close trend lines to separate.
    if(kind==='line')axis.scale=true;
    if(intent==='change' && kind==='bar' && names.length===1){
      option.legend.show=false;
      option.graphic={type:'text',left:'center',top:12,style:{text:'{pos|●  正值}      {neg|●  负值}',
        rich:{pos:{fill:palette[0]},neg:{fill:palette[3]}}}};
    }
    axis.splitLine={lineStyle:{color:'#E2E8F0',type:'dashed'}};
    category.axisLine={lineStyle:{color:'#bdcad7'}};
    category.axisLabel.color='#455e72';
    category.axisTick={show:false};
    if(kind==='horizontal_bar')category.axisLabel.width=Math.min(155,el.clientWidth*.34);
    if(kind==='donut'||kind==='pie'){
      Object.assign(series[0],{itemStyle:{borderWidth:2,borderColor:'#fff'},avoidLabelOverlap:true,
        label:{show:true,formatter:'{d}%',color:'#243746'},radius:kind==='donut'?['39%','61%']:'61%'});
    }
    series.forEach((s,i)=>{
      if(s.type==='line'){
        s.lineStyle={width:2.5,type:i%2?'dashed':'solid'};
        s.symbol=i%2?'diamond':'circle';
        s.symbolSize=7;s.showSymbol=x.length<=24;
      }
      if(s.type==='bar'){
        s.barMaxWidth=38;
        if(intent==='change' && kind==='bar' && names.length===1)s.itemStyle={color:p=>p.value==null||p.value===0?'#64748B':p.value>0?'#245A81':'#9B6A27'};
      }
    });
  }
  const projection=items=>JSON.stringify(items.map(({type,name,data})=>[type,name||'',data]));
  const expected=projection(series);
  chart.setOption({...option,series});
  function verify(){
    const actual=chart.getOption();
    const axes=['xAxis','yAxis'].every(k=>!option[k]?.data||JSON.stringify(option[k].data)===JSON.stringify(actual[k][0].data));
    const radar=kind!=='radar'||JSON.stringify(actual.radar[0].indicator.map(i=>i.name))===JSON.stringify(x);
    const ok=axes && radar && expected===projection(actual.series) && chart.getWidth()>0 && chart.getHeight()>0;
    status.textContent=ok?'数据绑定已核对':'图表绑定异常';
    if(!ok)throw Error('CHART_BINDING_MISMATCH');
  }
  verify();
  const observer=new ResizeObserver(()=>{
    if(!el.isConnected){observer.disconnect();chart.dispose();return}
    chart.resize();
    verify();
  });
  observer.observe(el);
})
