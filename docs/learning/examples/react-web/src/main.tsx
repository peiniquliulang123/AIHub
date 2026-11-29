import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import App from './App'
import './style.css'

const root = document.getElementById('root')
if (!root) throw new Error('找不到挂载节点 #root')
createRoot(root).render(<StrictMode><App /></StrictMode>)
