import { createRouter, createWebHistory } from 'vue-router'

const routes = [
  {
    path: '/',
    component: () => import('@/layout/SimLayout.vue'),
    children: [
      {
        path: '',
        name: 'Dashboard',
        component: () => import('@/views/dashboard/DashboardView.vue'),
        meta: { title: '驾驶舱' },
      },
      {
        path: 'journey',
        name: 'Journey',
        component: () => import('@/views/journey/JourneyView.vue'),
        meta: { title: '门诊链路' },
      },
      {
        path: 'infusion',
        name: 'Infusion',
        component: () => import('@/views/infusion/InfusionView.vue'),
        meta: { title: '输液室' },
      },
      {
        path: 'robot',
        name: 'RobotDispatch',
        component: () => import('@/views/robot/RobotDispatchView.vue'),
        meta: { title: '机器人调度' },
      },
      {
        path: 'devices',
        name: 'Devices',
        component: () => import('@/views/devices/DevicesView.vue'),
        meta: { title: '设备遥测总览' },
      },
    ],
  },
]

const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes,
})

export default router
