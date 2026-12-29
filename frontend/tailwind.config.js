/** @type {import('tailwindcss').Config} */
export default {
  content: ['./index.html', './src/**/*.{js,ts,jsx,tsx}'],
  theme: {
    extend: {
      colors: {
        tb: {
          primary: '#305680',
          secondary: '#527dad',
          hue3: '#a7c1de',
          dark: '#223e5d',
          bg: '#eeeeee',
          critical: 'rgb(209, 39, 48)',
          major: 'rgb(246, 103, 22)',
          minor: 'rgb(250, 164, 5)',
          warning: 'rgb(242, 218, 5)',
        },
      },
      boxShadow: {
        tb: '0 2px 1px -1px rgba(0,0,0,0.12), 0 1px 1px 0 rgba(0,0,0,0.08), 0 1px 3px 0 rgba(0,0,0,0.06)',
        'tb-md': '0 4px 12px rgba(0,0,0,0.12), 0 2px 4px rgba(0,0,0,0.06)',
      },
      fontFamily: {
        sans: ['Roboto', '"Microsoft YaHei"', '"PingFang SC"', '"Helvetica Neue"', 'sans-serif'],
        mono: ['"Roboto Mono"', 'ui-monospace', 'SFMono-Regular', 'Menlo', 'monospace'],
      },
    },
  },
  plugins: [],
};
