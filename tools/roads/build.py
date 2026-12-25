"""Overture road segments -> compact graph for the app (assets/roads.bin, gzip).
Big-endian: magic 'RD01', nodeCount, edgeCount, then per edge: from i32, to i32, flags u8, points u16, first lat/lon i32 (1e-6 deg), then i16 deltas."""
import sys,struct,gzip,math,collections
import pyarrow.parquet as pq, pyarrow.compute as pc, shapely
src,dst=sys.argv[1:3]
CAR={'motorway':0,'trunk':0,'primary':0,'secondary':0,'tertiary':0,'residential':1,'living_street':1,'unclassified':1,'unknown':1,'service':2,'track':3}
t=pq.read_table(src); t=t.filter(pc.equal(t['subtype'],'road'))
rows=t.select(['geometry','class','connectors','access_restrictions']).to_pylist()
nodes={}; out=[]; stat=collections.Counter(); one=0
def denied(ar):
    f=b=False
    for a in ar or []:
        if a.get('access_type')!='denied': continue
        w=a.get('when') or {}
        if w.get('during') or w.get('mode') or w.get('using') or w.get('recognized') or w.get('vehicle'): continue
        if w.get('heading')=='forward': f=True
        elif w.get('heading')=='backward': b=True
    return f,b
for r in rows:
    k=CAR.get(r['class'])
    if k is None: continue
    line=shapely.from_wkb(r['geometry']); c=list(line.coords)
    klat=math.cos(math.radians(c[0][1])); L=[0.0]
    for p,q in zip(c,c[1:]): L.append(L[-1]+math.hypot((q[0]-p[0])*klat,q[1]-p[1]))
    if L[-1]==0: continue
    cs=sorted((x['at'],x['connector_id']) for x in r['connectors'])
    f,b=denied(r['access_restrictions']); one+=f or b
    fl=k|(4 if f else 0)|(8 if b else 0)
    def at(s):
        for i in range(len(L)-1):
            if s<=L[i+1]:
                u=(s-L[i])/((L[i+1]-L[i]) or 1); return (c[i][0]+u*(c[i+1][0]-c[i][0]),c[i][1]+u*(c[i+1][1]-c[i][1]))
        return c[-1]
    for (a0,n0),(a1,n1) in zip(cs,cs[1:]):
        if a1<=a0: continue
        s0,s1=a0*L[-1],a1*L[-1]; e=1e-9
        pts=[at(s0)]+[c[i] for i in range(len(c)) if s0+e<L[i]<s1-e]+[at(s1)]
        q=[(round(y*1e6),round(x*1e6)) for x,y in pts]
        full=[q[0]]
        for p in q[1:]:
            o=full[-1]; n=max(1,math.ceil(max(abs(p[0]-o[0]),abs(p[1]-o[1]))/32000))
            full+=[(o[0]+(p[0]-o[0])*j//n,o[1]+(p[1]-o[1])*j//n) for j in range(1,n+1)]
        i0=nodes.setdefault(n0,len(nodes)); i1=nodes.setdefault(n1,len(nodes))
        out.append((i0,i1,fl,full)); stat[k]+=1
buf=bytearray(b'RD01'+struct.pack('>ii',len(nodes),len(out)))
for i0,i1,fl,p in out:
    buf+=struct.pack('>iiBHii',i0,i1,fl,len(p),*p[0])
    for o,q in zip(p,p[1:]): buf+=struct.pack('>hh',q[0]-o[0],q[1]-o[1])
z=gzip.compress(bytes(buf),9); open(dst,'wb').write(z)
print('nodes',len(nodes),'edges',len(out),dict(stat),'oneway segs',one,'raw',len(buf),'gz',len(z))
