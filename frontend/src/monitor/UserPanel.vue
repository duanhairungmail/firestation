<script setup lang="ts">
import {computed,ref} from 'vue'
import {message,request,roles,type Role} from './api'

type User={account:string,name:string,role:Role,revision:string}
const props=defineProps<{account:string}>()
const users=ref<User[]>([])
const form=ref<User>()
const password=ref(''),confirm=ref('')
const error=ref(''),notice=ref(''),busy=ref(false)
const creating=computed(()=>form.value && !form.value.revision)
function protectedUser(u:User) {return u.account==='admin'||u.account===props.account}
function clear() {
  form.value=undefined
  confirm.value=password.value=''
  error.value=notice.value=''
}
function canLeave() {
  return !busy.value && (!form.value || window.confirm('放弃尚未保存的用户资料？'))
}
defineExpose({canLeave})
async function load() {
  if (!canLeave()) return
  clear()
  busy.value=true
  try { users.value=await request<User[]>('users') }
  catch(e) {error.value=message(e)}
  finally {busy.value=false}
}
function edit(user?:User) {
  if (!canLeave()) return
  clear()
  form.value=user?{...user}:{account:'',name:'',role:'oper',revision:''}
}
async function save() {
  if (!form.value || busy.value) return
  const {account,name,role,revision}=form.value
  if (password.value!==confirm.value) {error.value='两次口令输入不一致';return}
  const old=users.value.find(u=>u.account===account)
  if (creating.value && old) {error.value='登录名已存在';return}
  if (role==='admin' && old?.role!=='admin' && !window.confirm('授予 '+account+' 全部管理和设备操作权限？')) return
  busy.value=true
  error.value=''
  try {
    const result=await request<User>('users',undefined,creating.value?'POST':'PUT',
      {account,name,role,password:password.value||undefined,revision:revision||undefined})
    if (old) users.value=users.value.map(u=>u.account===account?result:u)
    else users.value.push(result)
    clear()
    notice.value=account+(old?' 已更新，原会话已失效':' 已创建，可以登录')
  } catch(e) {error.value=message(e)}
  finally {busy.value=false;password.value=confirm.value=''}
}
async function remove(u:User) {
  if (busy.value || protectedUser(u) || !window.confirm('删除账号 '+u.account+' 并终止其登录权限？')) return
  clear()
  busy.value=true
  try {
    await request('users',undefined,'DELETE',{account:u.account,revision:u.revision})
    users.value=users.value.filter(item=>item.account!==u.account)
    notice.value='已删除 '+u.account
  } catch(e) {error.value=message(e)}
  finally {busy.value=false}
}
void load()
</script>
<template>
<div class="user-panel">
  <div class="bar">
    <h3>本站账号</h3><small>内置管理员和当前账号受保护</small><span class="spacer"></span>
    <button :disabled="busy" @click="load">刷新列表</button>
    <button class="active" :disabled="busy||!!form" @click="edit()">新增用户</button>
  </div>
  <p v-if="error" role="alert">{{error}}</p><p v-if="notice" class="FRESH" role="status">{{notice}}</p>
  <form v-if="form" class="panel" @submit.prevent="save">
    <h3>{{creating?'新增用户':'编辑用户'}}</h3>
    <fieldset :disabled="busy">
      <label>登录名<input name="account" v-model.trim="form.account" :disabled="!creating" required maxlength="16"
        pattern="[a-z][a-z0-9_\-]{0,15}" autocomplete="off" placeholder="小写字母开头，最多 16 位"></label>
      <label>姓名<input name="name" v-model.trim="form.name" required maxlength="48" autocomplete="off"></label>
      <label>所属角色<select v-model="form.role" name="role"><option v-for="(label,key) in roles" :key="key" :value="key">{{label}}</option></select></label>
      <label>{{creating?'口令':'新口令（留空保留原口令）'}}<input name="password" v-model="password" type="password" :required="!!creating" minlength="10" maxlength="128" autocomplete="new-password"></label>
      <label>确认口令<input name="confirm" v-model="confirm" type="password" :required="!!password" maxlength="128" autocomplete="new-password"></label>
    </fieldset>
    <small>口令为 10～128 个字符。保存修改后，该账号须重新登录。</small>
    <div class="bar"><button class="active" :disabled="busy">保存用户</button><button type="button" :disabled="busy" @click="clear">取消</button></div>
  </form>
  <table>
    <thead><tr><th>登录名</th><th>姓名</th><th>所属角色</th><th>操作</th></tr></thead>
    <tbody><tr v-for="u in users" :key="u.account">
      <td>{{u.account}}</td><td>{{u.name}}</td><td>{{roles[u.role]}}</td>
      <td><small v-if="protectedUser(u)">{{u.account==='admin'?'内置管理员':'当前账号'}}</small>
        <template v-else>
          <button :disabled="busy||!!form" @click="edit(u)">编辑</button>
          <button class="hot" :disabled="busy||!!form" @click="remove(u)">删除</button>
        </template>
      </td>
    </tr></tbody>
  </table>
</div>
</template>
<style scoped>
fieldset{padding:16px 0;border:0;display:grid;grid-template-columns:repeat(auto-fit,minmax(205px,1fr));gap:15px}
label{display:grid;gap:6px;color:#bcd2ed}
input,select{min-width:0;padding:9px;background:#081c32;color:#f3f9ff;border:1px solid #345b80;border-radius:5px}
td{white-space:normal;overflow-wrap:anywhere}
td button+button{margin-left:10px}
</style>
