// The SDK parsed a single SELECT but did not execute it. Resolve the complete
// name set against immutable, manifest-verified aliases. Never alter SQL text.
export function supplyBinding(input,receipt,catalog){
  const names=receipt.unboundTables;
  if(Object.hasOwn(input,'tables') || receipt.code!=='INVALID_REQUEST' ||
      !Array.isArray(names)||!names.length||names.length>32)return;
  const pairs=[];
  for(const name of names){
    if(typeof name!=='string'||!/^[a-z][a-z0-9_]{0,63}$/.test(name))return;
    const hits=catalog.filter(r=>r.alias?.toLowerCase()===name);
    if(hits.length!==1||!hits[0].datasetReference)return;
    pairs.push([name,hits[0].datasetReference]);
  }
  return Object.fromEntries(pairs);
}
