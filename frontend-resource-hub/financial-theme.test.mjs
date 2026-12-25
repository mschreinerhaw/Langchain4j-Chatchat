import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {runInNewContext} from 'node:vm';

const source=readFileSync(new URL('./report-assets/spec2/financial.js',import.meta.url),'utf8');
const {createFinancialTheme,financialChartView,financialNumber}=runInNewContext(
  source+';({createFinancialTheme,financialChartView,financialNumber})');
function chart(names,values,kind='bar',options={}){
  const categories=['A','B','C'];
  const model={categories,names,values,kind,options};
  const option={xAxis:{type:'category'},yAxis:{type:'value'},
    series:names.map((name,i)=>({name,data:values[i],type:kind==='area'?'line':kind}))};
  return createFinancialTheme([model])(option,model);
}

test('ranking is stable, aligned and presentation only',()=>{
  const raw={kind:'horizontal_bar',intent:'ranking',categories:['A','B','C','D'],
    values:[[null,2,3,2],[8,7,6,5]]};
  const view=financialChartView(raw);
  assert.equal(view.categories.join(), 'C,B,D,A');
  assert.equal(financialChartView({...raw,kind:'bar'}).kind,'horizontal_bar');
  assert.equal(financialChartView({...raw,kind:'line'}).kind,'line');
  assert.equal(view.values[1].join(), '6,7,5,8');
  assert.equal(raw.categories.join(), 'A,B,C,D');
  assert.equal(financialChartView({...raw,intent:'comparison'}).categories,raw.categories);
});

test('independent magnitudes have labelled axes while historical lines share scales',()=>{
  const values=[[100,200,300],[1,2,3]];
  const bars=chart(['成交额','手续费'],values);
  assert.equal(bars.yAxis.length,2);
  assert.ok([bars.xAxis,...bars.yAxis].every(a=>a.axisLabel.color==='#738098'));
  assert.ok(bars.series.every(s=>s.label.color==='#263550'));
  assert.equal(bars.legend.textStyle.color,'#182D44');
  assert.equal(bars.series[1].yAxisIndex,1);
  assert.equal(bars.series[0].itemStyle.color,'#2478E9');
  assert.equal(bars.series[1].itemStyle.color,'#8B5CE7');
  assert.equal(bars.series[1].itemStyle.borderRadius,0);
  assert.equal(chart(['手续费'],[values[1]]).series[0].itemStyle.color,'#8B5CE7');
  const lines=chart(['成交额','历史成交额'],values,'line');
  assert.equal(lines.yAxis.type,'value');
  assert.equal(lines.series[0].lineStyle.type,'solid');
  assert.equal(lines.series[1].lineStyle.type,'dashed');
  assert.equal(lines.series[1].lineStyle.color,'#8999AC');
  assert.equal(chart(['成交额'],[values[0]],'area').series[0].areaStyle.color,'#2478E9');
});

test('direction has explicit or clear semantic meaning, with neutral override',()=>{
  const values=[[1,0,-1]];
  for(const [name,opts] of [['盈亏',{}],['x',{semantic:'growth'}]]){
    const color=chart([name],values,'bar',opts).series[0].itemStyle.color;
    assert.deepEqual(values[0].map(value=>color({value})),['#C62828','#94A3B8','#16834B']);
  }
  assert.equal(chart(['变化量'],values).series[0].itemStyle.color,'#2478E9');
  assert.equal(chart(['盈亏'],values,'bar',{semantic:'neutral'}).series[0].itemStyle.color,'#2478E9');
  assert.equal(financialNumber({unit:'元'})(123456.789),'123,456.79元');
  assert.equal(financialNumber({format:'fraction'})(.123),'12.30%');
  assert.equal(financialNumber({format:'percent'})(12.3),'12.30%');
});

test('signed labels preserve data, neutral counts and explicit semantics',()=>{
  const values=[[12.36,-8.52,0]];
  const [change,count]=chart(['差异值','差异笔数'],[...values,...values]).series;
  assert.deepEqual(values[0].map(value=>change.label.formatter({value})),['{gain|+12.36}','{loss|-8.52}','{flat|0}']);
  assert.equal(change.label.rich.gain.color,'#DC5555');
  assert.equal(change.label.rich.loss.color,'#26966F');
  assert.equal(change.label.rich.flat.color,'#8491A4');
  assert.equal(count.label.formatter({value:156}),'156');
  assert.equal(chart(['盈亏'],values,'bar',{semantic:'neutral'}).series[0].label.formatter({value:3}),'3');
});
