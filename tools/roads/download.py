"""Downloads the road segments of one area from Overture Maps (OpenStreetMap data, ODbL).
Usage: download.py WEST SOUTH EAST NORTH out.parquet   (needs pyarrow; build.py also needs shapely)"""
import sys,os,time,concurrent.futures as cf
import pyarrow.parquet as pq, pyarrow.compute as pc, pyarrow as pa
from pyarrow import fs
from urllib.parse import urlparse
p=os.environ.get('HTTPS_PROXY') or os.environ.get('https_proxy')
s3=fs.S3FileSystem(anonymous=True,region='us-west-2',**({'proxy_options':p} if p else {}))
W,S,E,N=map(float,sys.argv[1:5])
base='overturemaps-us-west-2/release/2026-12-16.0/theme=transportation/type=segment/'
files=[f.path for f in s3.get_file_info(fs.FileSelector(base)) if f.path.endswith('parquet')]
print(len(files),flush=True);t=time.time()
def scan(f):
    pf=pq.ParquetFile(f,filesystem=s3); md=pf.metadata; idx={md.schema.column(i).path:i for i in range(md.num_columns)}
    hit=[]
    for g in range(md.num_row_groups):
        r=md.row_group(g); st=lambda c:r.column(idx['bbox.'+c]).statistics
        if st('xmin').min<=E and st('xmax').max>=W and st('ymin').min<=N and st('ymax').max>=S: hit.append(g)
    if not hit: return None
    cols=[c for c in ['id','bbox','geometry','subtype','class','subclass','connectors','names','access_restrictions','level_rules','road_flags'] if c in pf.schema_arrow.names]
    t=pf.read_row_groups(hit,columns=cols); b=t['bbox'].combine_chunks()
    m=pc.and_(pc.and_(pc.less_equal(b.field('xmin'),E),pc.greater_equal(b.field('xmax'),W)),pc.and_(pc.less_equal(b.field('ymin'),N),pc.greater_equal(b.field('ymax'),S)))
    return t.filter(m)
with cf.ThreadPoolExecutor(16) as ex: r=[x for x in ex.map(scan,files) if x is not None and len(x)]
t2=pa.concat_tables(r); pq.write_table(t2,sys.argv[5]); print(len(t2),time.time()-t)
print(pc.value_counts(t2['class']).to_pylist()); print(pc.value_counts(t2['subclass']).to_pylist())
