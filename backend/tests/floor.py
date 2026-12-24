"""平面图、区域和定位集成测试，只使用回环临时库和模拟读计划。"""
import http.client
import json
import socket
import struct
import subprocess
import sys
import zlib
from concurrent.futures import ThreadPoolExecutor
from threading import Event
from urllib.parse import urlencode

from integration import ADMIN, HOST, app, mysql, simulate
from lab import Client


def png(width=1000, height=500):
    def chunk(kind, data):
        return struct.pack('>I', len(data)) + kind + data + struct.pack('>I', zlib.crc32(kind+data))
    head = struct.pack('>IIBBBBB', width, height, 8, 2, 0, 0, 0)
    return (b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', head) +
            chunk(b'IDAT', zlib.compress((b'\0'+b'\x21\x42\x68'*width)*height)) + chunk(b'IEND', b''))


def image(api, module, args, data=None, status=200, mime='image/png'):
    conn = http.client.HTTPConnection(HOST, api.port, timeout=10)
    try:
        path = 'image' if data is None else 'plans'
        conn.request('GET' if data is None else 'POST', f'/api/v1/floor/{module}/{path}?'+urlencode(args),
                     data, {'Cookie':api.cookie, 'Content-Type':mime})
        response = conn.getresponse()
        raw = response.read()
        assert response.status == status, (response.status, raw[:250])
        assert response.getheader('Cache-Control')=='no-store'
        if status==200 and data is None:
            assert response.getheader('Content-Type')==mime
            return raw
        return json.loads(raw)
    finally:
        conn.close()


def check(db, sql, port):
    path = 'floor/current/layout'
    other_path = 'floor/smoke/layout'
    for mode, module, other in [('s','smoke','current'),('c','current','smoke')]:
        with app(db,port,mode=mode,name='floor-'+mode+'.log') as api:
            api.call('floor/'+module+'/layout',status=401)
            image(api,module,{},status=401)
            image(api,module,{},png(),401)
            api.login()
            api.call('floor/'+other+'/layout',status=403)
            api.call('floor/'+other+'/layout','PUT',{},403)
            image(api,other,{},status=403)
            image(api,other,{},png(),403)
            layout=api.call('floor/'+module+'/layout')
            assert len(layout['devices'])==1 and len(layout['devices'][0]['loops'])==(0 if mode=='s' else 6)
            api.call('session','DELETE',status=204)
            api.call('floor/'+module+'/layout',status=401)
            print('PASS',mode,'会话与模块隔离',flush=True)

    def fixture(statement):
        return sql('USE firestation_sim_sc; '+statement).stdout.strip()

    with app(db,port,name='floor-sc.log',period=500) as api:
        api.call(path,'PUT',{},401)
        station=api.login()
        data=api.call(path)
        assert data['revision']==0 and not data['plans'] and data['stationId']==station['stationId']
        def stamp():
            return {k:data[k] for k in ('stationId','revision','networkRevision')}
        def edit(action,status=200,**args):
            nonlocal data
            response=api.call(path,'PUT',dict(stamp(),action=action,**args),status)
            if status==200:
                assert data['revision']+1==response['revision']
                data=response
            else:
                assert api.call(path)==data
            return response
        def upload(id=0,areaId=1,name='一楼',content=None):
            nonlocal data
            data=image(api,'current',dict(stamp(),id=id,areaId=areaId,name=name),content or png())
            return data['revision']
        api.call(path,'PUT',dict(stamp(),action='area',id=0,parentId=0,name='A',stationId='W-S'),400)
        edit('area',id=0,parentId=0,name='主楼')
        edit('area',409,id=0,parentId=0,name=' 主楼 ')
        edit('area',id=0,parentId=1,name='东区')
        edit('area',409,id=1,parentId=2,name='主楼')
        edit('area',409,id=1,parentId=1,name='主楼')
        edit('area',id=2,parentId=0,name='西区')
        edit('area',id=2,parentId=1,name='西区')
        assert '西区' in edit('deleteArea',409,id=1)['message']
        edit('deleteArea',id=2)
        edit('deleteArea',400,id=0)
        params=dict(stamp(),id=0,areaId=1,name='图纸')
        for bad in (b'not a png',png()[:44],png(8193,1)):
            image(api,'current',params,bad,400)
        image(api,'current',params,png(),400,'image/jpeg')
        image(api,'current',dict(params,areaId=999),png(),404)
        assert api.call(path)==data
        plan=upload()
        address=dict(stationId=station['stationId'],id=plan,version=plan)
        assert image(api,'smoke',address)==png()
        image(api,'current',dict(address,stationId='W-C'),status=404)
        assert '一楼' in edit('deleteArea',409,id=1)['message']
        point=dict(deviceId='C-A',planId=plan,version=plan,x=.25,y=.4)
        for change in [dict(loopNo=n) for n in (0,7,-1,1.2,'3',True)]+[dict(x=-.1),dict(y=1.2),dict(x='0')]:
            edit('mark',400,**(point|change))
        edit('mark',404,**dict(point,deviceId='S-A'))
        edit('mark',409,**dict(point,version=0))
        edit('mark',**point)
        for n in range(1,7):
            edit('mark',loopNo=n,**point)
        assert [m['scope'] for m in data['marks']]==list(range(7))
        assert not api.call(other_path)['marks']
        assert '第6路' in edit('deletePlan',409,id=plan)['message']
        api.call(other_path,'PUT',dict(stamp(),action='deletePlan',id=plan),409)
        old=data['marks']
        version=upload(id=plan,content=png(500,250))
        assert data['marks']==old and data['plans'][0]['version']==version
        image(api,'current',address,status=404)
        address['version']=version
        assert image(api,'current',address)==png(500,250)
        point['version']=version
        edit('mark',loopNo=3,**point)
        assert [m['scope'] for m in data['marks'] if m['version']==version]==[3]
        fixture("CREATE TRIGGER reject_map BEFORE INSERT ON station_log FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test';")
        edit('mark',503,**dict(point,x=1,y=0))
        fixture('DROP TRIGGER reject_map;')
        client=Client(api.port)
        client.login()
        with ThreadPoolExecutor(2) as pool:
            results=list(pool.map(lambda c:c.call(path,'PUT',dict(stamp(),action='unmark',deviceId='C-A',loopNo=6),(200,409)),(api,client)))
        assert sum('revision' in result for result in results)==1
        data=api.call(path)
        assert data in results and len(data['marks'])==6
        for n in range(1,6):
            edit('unmark',deviceId='C-A',loopNo=n)
        empty=upload(name='临时图')
        edit('deletePlan',id=empty)
        assert int(fixture("SELECT count(*) FROM station_log WHERE action_name='设备定位' AND http_status=200;"))==8
        assert api.call('station')['networkRevision']==station['networkRevision']
        print('PASS SC 区域树、图片、坐标、整机及六路、换图复核、并发与事务回滚',flush=True)
    with app(db,port,name='floor-restart.log') as api:
        api.login()
        assert api.call(path)==data and image(api,'current',address)==png(500,250)
        print('PASS 同库重启与图纸读回',flush=True)
        if '--ui' in sys.argv:
            subprocess.run(['node','tests/floor-ui.mjs',*sys.argv[1:]],input=json.dumps(dict(port=api.port,password=ADMIN)),
                           text=True,check=True,timeout=120)


if __name__=='__main__':
    with mysql() as (db,sql), socket.socket() as listener, ThreadPoolExecutor(1) as pool:
        listener.bind((HOST,0))
        listener.listen()
        stop=Event()
        job=pool.submit(simulate,listener,stop)
        try:
            check(db,sql,listener.getsockname()[1])
        finally:
            stop.set()
            job.result()
